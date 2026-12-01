package dev.isatlas.core

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable data class OfficialPackageInfo(
    val id: String, val name: String, val version: String, val source: SourceAttribution,
    val license: String, val required: Boolean, val csrCount: Int, val supplementCount: Int,
    val file: String, val sha256: String,
    val registerKind: String = "CSR",
)
@Serializable private data class OfficialPackageIndex(val schemaVersion: Int, val packages: List<OfficialPackageInfo>)

/** Reads trusted official archives; local ZIP imports use a separate validator. */
class OfficialPackages(index: String, read: (String) -> ByteArray) {
    var packages: List<OfficialPackageInfo>
        private set
    private var iommu: List<RegisterDefinition> = emptyList()
    private val objects = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()
    private val decodedRegisters = java.util.concurrent.ConcurrentHashMap<JsonElement, RegisterDefinition>()
    private fun objectFile(namespace: String, path: String): JsonObject = objects.getOrPut("$namespace/$path") {
        Json.parseToJsonElement(archives.getValue(namespace).getValue(path)).jsonObject
    }

    internal fun attachIommu(bytes: ByteArray, sha256: String): OfficialPackages {
        require(packages.none { it.id == "iommu" })
        val decoded = IommuPackage.decode(bytes, sha256)
        iommu = decoded.second
        packages = packages + decoded.first
        return this
    }
    private val archives: Map<String, Map<String, String>>
    private val instructions by lazy {
        val manual = archives.getValue("manual")
        InstructionCatalog.decodeFiles(manual.getValue("riscv-instructions.json")) { manual.getValue("inst/$it") }
    }
    private val addonInstructions by lazy {
        archives.filterKeys { it in setOf("p", "ime", "ame") }.mapValues { (namespace, files) -> lazy {
            InstructionCatalog.decodeFiles(files.getValue("riscv-instructions.json")) { files.getValue("inst/$it") }
                .also { catalog ->
                    require(catalog.instructions.all { it.namespace == namespace && it.id.startsWith("$namespace-") })
                    require(catalog.pseudos.all { it.namespace == namespace && it.id.startsWith("$namespace-") })
                }
        } }
    }
    init {
        val decoded = Json.decodeFromString<OfficialPackageIndex>(index)
        val order = listOf("manual", "aia", "debug", "spmp", "p", "ime", "ame")
        val ids = decoded.packages.map { it.id }
        require(decoded.schemaVersion == 1 && ids.firstOrNull() == "manual" &&
            ids == order.filter { it in ids }) { "官方包索引必须以 Manual 为基础，且不能重复或包含未知包" }
        packages = decoded.packages
        require(packages.filter { it.required }.map { it.id } == listOf("manual"))
        archives = packages.associate { info ->
            require(info.file == "packages/${info.id}.zip")
            val bytes = read(info.file)
            require(LocalPackages.sha256(bytes) == info.sha256) { "内置数据包校验失败：${info.id}" }
            val files = linkedMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var total = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(!entry.isDirectory && !entry.name.contains("..") && !entry.name.startsWith("/"))
                    require(entry.name !in files && files.size < 4096)
                    val data = LocalPackages.readBounded(zip, 1024 * 1024)
                    total += data.size
                    require(total <= 24 * 1024 * 1024)
                    files[entry.name] = data.toString(Charsets.UTF_8)
                }
            }
            val manifest = Json.parseToJsonElement(files.getValue("manifest.json")).jsonObject
            require(manifest.getValue("schemaVersion").jsonPrimitive.int == 1)
            require(manifest.getValue("id").jsonPrimitive.content == info.id)
            require(manifest.getValue("version").jsonPrimitive.content == info.version)
            require(manifest.getValue("csr").jsonArray.size == info.csrCount)
            require(manifest.getValue("overlays").jsonArray.size == info.supplementCount)
            info.id to files
        }
    }

    fun catalogs(enabled: Set<String>, compiler: CompilerIsaOptions): LocalCatalogs {
        require(enabled.all { id -> packages.any { it.id == id } })
        val registers = linkedMapOf<String, JsonElement>()
        var metadata: JsonObject? = null
        packages.filter { (it.required || it.id in enabled) && it.id != "iommu" }.forEach { info ->
            val files = archives.getValue(info.id)
            val manifest = objectFile(info.id, "manifest.json")
            if (info.required) metadata = manifest.getValue("catalog").jsonObject
            manifest.getValue("csr").jsonArray.forEach { path ->
                val reg = objectFile(info.id, path.jsonPrimitive.content)
                val id = reg.getValue("id").jsonPrimitive.content
                require(registers.put(id, reg) == null) { "内置 CSR 重复：$id" }
            }
            manifest.getValue("overlays").jsonArray.forEach { path ->
                val overlay = objectFile(info.id, path.jsonPrimitive.content)
                val id = overlay.getValue("id").jsonPrimitive.content
                registers[id] = patch(registers.getValue(id), overlay.getValue("patch").jsonObject)
            }
        }
        val header = Json.decodeFromJsonElement<DataPack>(JsonObject(metadata!! + ("registers" to JsonArray(emptyList()))))
        val base = header.copy(registers = registers.values.map { record ->
            decodedRegisters.getOrPut(record) { Json.decodeFromJsonElement<RegisterDefinition>(record) }
        })
        val pack = base.copy(registers = base.registers + if ("iommu" in enabled) iommu else emptyList()).also(Catalog::validate)
        val usePacked = "p" in enabled
        val addons = addonInstructions.filterKeys { it in enabled }.values.map { it.value }
        val catalog = instructions.copy(instructions = instructions.instructions + addons.flatMap { it.instructions },
            pseudos = instructions.pseudos + addons.flatMap { it.pseudos })
        require(catalog.instructions.map { it.id }.distinct().size == catalog.instructions.size)
        var options = if (usePacked) compiler.copy(tokens = (compiler.tokens + "p").distinct(),
            dependencies = compiler.dependencies + ("p" to listOf("i", "zmmul", "zba", "zbb"))) else compiler
        for (namespace in listOf("ime", "ame").filter { it in enabled }) {
            val extensions = Json.parseToJsonElement(archives.getValue(namespace).getValue("isa-extensions.json")).jsonObject
            val tokens = extensions.getValue("tokens").jsonArray.map { it.jsonPrimitive.content }
            val dependencies = extensions.getValue("dependencies").jsonObject.mapValues { (_, values) ->
                values.jsonArray.map { it.jsonPrimitive.content }
            }
            require(tokens.distinct().size == tokens.size && tokens.all {
                if (namespace == "ame") it == "ztt" else it.matches(Regex("zvv[a-z0-9]+"))
            })
            require(dependencies.keys == tokens.toSet())
            require(dependencies.values.flatten().all { it in tokens || it in compiler.tokens })
            options = options.copy(tokens = (options.tokens + tokens).distinct(), dependencies = options.dependencies + dependencies)
        }
        val mmioCount = pack.registers.count { it.locator is RegisterLocator.Mmio }
        val coverage = "${pack.registers.size - mmioCount} 个 CSR" + (if (mmioCount > 0) " · $mmioCount 个 MMIO" else "") + " · ${pack.registers.sumOf { it.fields.size }} 个字段"
        return LocalCatalogs(pack.copy(coverage = coverage), catalog, options)
    }

    private fun key(value: JsonElement, kind: String): String {
        val obj = value.jsonObject
        return when (kind) {
            "fields" -> obj.getValue("name").jsonPrimitive.content
            "sources" -> obj.getValue("namespace").jsonPrimitive.content
            "regions" -> listOf(obj["view"]?.jsonPrimitive?.content.orEmpty(), obj.getValue("label").jsonPrimitive.content,
                obj.getValue("layouts").jsonArray.joinToString(",") { b ->
                    val bits = b.jsonObject
                    listOf("xlen", "msb", "lsb").joinToString(":") { bits.getValue(it).jsonPrimitive.content }
                }).joinToString("|")
            else -> error("不支持的补充列表")
        }
    }

    private fun patch(value: JsonElement?, change: JsonObject): JsonElement {
        change["set"]?.let { return it }
        change["append"]?.let {
            val parts = listOf(value?.jsonPrimitive?.content.orEmpty(), it.jsonPrimitive.content)
            return JsonPrimitive(if (change["join"]?.jsonPrimitive?.boolean == true)
                parts.map(String::trim).filter(String::isNotEmpty).joinToString(" ") else parts.joinToString(""))
        }
        val remove = change.getValue("remove").jsonArray.map { it.jsonPrimitive.content }.toSet()
        change["object"]?.let { edits ->
            val result = value?.jsonObject?.toMutableMap() ?: linkedMapOf()
            remove.forEach(result::remove)
            edits.jsonObject.forEach { (k, v) -> result[k] = patch(result[k], v.jsonObject) }
            return JsonObject(result)
        }
        change["list"]?.let { kind ->
            val result = value?.jsonArray.orEmpty().associateBy { key(it, kind.jsonPrimitive.content) }.toMutableMap()
            remove.forEach(result::remove)
            change.getValue("items").jsonArray.forEach { item ->
                val edit = item.jsonObject
                val k = edit.getValue("key").jsonPrimitive.content
                result[k] = patch(result[k], edit.getValue("patch").jsonObject)
            }
            return JsonArray(result.values.toList())
        }
        val result = value!!.jsonArray.filter { it.jsonPrimitive.content !in remove }.toMutableList()
        change.getValue("add").jsonArray.forEach { if (it !in result) result.add(it) }
        return JsonArray(result)
    }
}
