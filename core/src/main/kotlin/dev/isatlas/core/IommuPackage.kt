package dev.isatlas.core

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.*

/** The published MMIO source package is decoded separately from CPU CSR archives. */
internal object IommuPackage {
    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.optional(key: String) = get(key)?.jsonPrimitive?.content.orEmpty()
    private fun JsonObject.values(key: String) = get(key)?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty()

    fun decode(bytes: ByteArray, hash: String): Pair<OfficialPackageInfo, List<RegisterDefinition>> {
        require(LocalPackages.sha256(bytes) == hash) { "IOMMU 数据校验失败" }
        val files = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var total = 0
            while (true) {
                val e = zip.nextEntry ?: break
                require(!e.isDirectory && e.name.matches(Regex("[A-Za-z0-9_./-]+")) && e.name.split('/').none { it == ".." || it.isEmpty() } && e.name !in files && files.size < 512)
                val data = LocalPackages.readBounded(zip, 1024 * 1024)
                total += data.size
                require(total <= 8 * 1024 * 1024)
                files[e.name] = data
            }
        }
        fun objectFile(path: String) = Json.parseToJsonElement(files.getValue(path).toString(Charsets.UTF_8)).jsonObject
        val manifest = objectFile("manifest.json")
        require(manifest.getValue("schemaVersion").jsonPrimitive.int == 2 && manifest.string("id") == "iommu")
        require(manifest.getValue("requiredFeatures").jsonArray.map { it.jsonPrimitive.content }.toSet() == setOf("mmio-registers-v1"))
        val source = manifest.getValue("source").jsonObject
        val attribution = SourceAttribution("iommu", manifest.string("name"), source.string("revision"), source.string("url"), source.string("license"))
        val names = manifest.getValue("registers").jsonArray.map { it.jsonPrimitive.content }
        require(names.isNotEmpty() && names.size <= 256 && names.distinct().size == names.size)
        require(files.keys == (names + listOf("manifest.json", "audit.json", "LICENSE.txt")).toSet())
        val hashes = manifest.getValue("fileHashes").jsonObject
        require(hashes.keys == names.toSet())
        val registers = names.map { path ->
            require(path.matches(Regex("mmio/[a-z0-9_]+\\.json")))
            require(LocalPackages.sha256(files.getValue(path)) == hashes.getValue(path).jsonPrimitive.content)
            val record = objectFile(path)
            require(record.string("namespace") == "iommu" && record.string("id") == "riscv/iommu/mmio/${record.string("name")}")
            require(record.string("sourceRevision") == attribution.revision && record.string("license") == attribution.license)
            val loc = record.getValue("locator").jsonObject
            require(loc.string("type") == "mmio" && loc.string("addressSpace") == "iommu" && loc.string("byteOrder") == "little")
            val width = loc.getValue("width").jsonPrimitive.int
            require(width in setOf(32, 64))
            val fields = mutableListOf<FieldDefinition>()
            val regions = mutableListOf<BitRegion>()
            val occupied = mutableSetOf<Int>()
            record.getValue("fields").jsonArray.forEach { raw ->
                val f = raw.jsonObject
                val hi = f.getValue("msb").jsonPrimitive.int
                val lo = f.getValue("lsb").jsonPrimitive.int
                require(lo >= 0 && hi in lo until width && (lo..hi).all { occupied.add(it) })
                val layout = listOf(BitLayout(width, hi, lo))
                val name = f.string("name")
                val access = f.string("access")
                if (name.lowercase() in setOf("reserved", "custom") || name == "0") {
                    regions += BitRegion(if (name == "custom") "自定义" else if (name == "0") "0" else if (access == "WPRI") "WPRI" else "保留", access, f.string("summary"), layout, f.string("sourceUrl"), f.string("summaryEn"))
                } else {
                    val ranges = f["valueRanges"]?.jsonArray.orEmpty().joinToString("；") { item ->
                        val range = item.jsonObject
                        "${range.string("first")}～${range.string("last")}：${range.string("summary")}"
                    }
                    fields += FieldDefinition(name, f.string("summary"), access, layout, f.values("values"), f.optional("condition"),
                        typeRule = listOf(f.optional("description"), ranges).filter { it.isNotBlank() }.joinToString(" "),
                        sourceUrl = f.string("sourceUrl"), summaryEn = f.string("summaryEn"), valuesEn = f.values("valuesEn"))
                }
            }
            require(occupied.size == width)
            RegisterDefinition(record.string("id"), record.string("name"), record.string("title"), record.string("summary"),
                RegisterLocator.Mmio(loc.getValue("offset").jsonPrimitive.int, width), "MMIO", "按字段", listOf(width),
                record.optional("condition"), record.string("notes"), record.string("sourceUrl"), fields, regions,
                "iommu", attribution.revision, attribution.license, summaryEn = record.string("summaryEn"), sources = listOf(attribution))
        }
        require(registers.map { it.locator.numericAddress }.distinct().size == registers.size)
        return OfficialPackageInfo("iommu", attribution.title, manifest.string("version"), attribution, attribution.license,
            false, registers.size, 0, "supplemental/iommu.zip", hash, "MMIO") to registers
    }
}
