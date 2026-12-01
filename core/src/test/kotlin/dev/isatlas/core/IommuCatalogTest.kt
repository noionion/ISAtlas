package dev.isatlas.core

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class IommuCatalogTest {
    private fun database(): OfficialDatabase {
        val path = System.getenv("ISATLAS_TEST_DATABASE")
        assumeTrue("Set ISATLAS_TEST_DATABASE to test a published database ZIP", path != null)
        return DatabaseUpdates.decode(File(path!!).readBytes())
    }

    @Test fun publishedDatabaseEnablesMmioAndDisablingRestoresBase() {
        val database = database()
        val packages = database.packages
        val info = packages.packages.single { it.id == "iommu" }
        assertEquals("MMIO", info.registerKind)
        assertFalse(info.required)
        val base = packages.catalogs(emptySet(), database.compiler)
        val active = packages.catalogs(setOf("iommu"), database.compiler)
        assertEquals(134, active.csr.registers.count { it.locator is RegisterLocator.Mmio })
        assertEquals(base.csr.registers.size + 134, active.csr.registers.size)
        assertEquals(base, packages.catalogs(emptySet(), database.compiler))
        assertEquals(base.instructions, active.instructions)
        assertEquals(base.compiler, active.compiler)
        assertTrue(Catalog.sourceAttributions(active.csr).any { it.namespace == "iommu" })
    }

    @Test fun searchUsesOffsetsAndIndependentHardwareWidths() {
        val database = database()
        val pack = database.packages.catalogs(setOf("iommu"), database.compiler).csr
        for (cpuWidth in listOf(32, 64)) {
            val hit = Search.query(pack, "0x8", cpuWidth, namespace = "iommu").single()
            assertEquals("fctl", hit.register.name)
            assertEquals(32, hit.register.layoutWidth(cpuWidth))
            assertEquals("偏移 +0x008", hit.register.locator.label)
            assertEquals("BE", Search.query(pack, "fctl.BE", cpuWidth, namespace = "iommu").single { it.field?.name == "BE" }.field!!.name)
            val cap = Search.query(pack, "capabilities", cpuWidth, namespace = "iommu").single { it.category == SearchCategory.CSR }.register
            assertEquals(64, cap.layoutWidth(cpuWidth))
        }
        assertTrue(InstructionCsr.resolve(pack, 8, 64).none { it.locator is RegisterLocator.Mmio })
        val ctl = pack.registers.single { it.name == "tr_req_ctl" }
        assertTrue(ctl.fields.single { it.name == "NW" }.values.getValue("1").contains("仅读"))
        assertTrue(pack.registers.single { it.name == "iohpmevt31" }.fields.single { it.name == "eventID" }.typeRule.contains("16384"))
    }

    @Test fun supplementalArchiveRejectsCorruptionAndUnsafePaths() {
        val bytes = byteArrayOf(1, 2, 3)
        assertThrows(IllegalArgumentException::class.java) { IommuPackage.decode(bytes, "0".repeat(64)) }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip -> zip.putNextEntry(ZipEntry("../manifest.json")); zip.write(bytes); zip.closeEntry() }
        val unsafe = out.toByteArray()
        assertThrows(IllegalArgumentException::class.java) { IommuPackage.decode(unsafe, LocalPackages.sha256(unsafe)) }
    }

    @Test fun mmioLayoutChecksAndCpuAddressSpacesStaySeparate() {
        val base = reviewedCatalog()
        val sample = base.registers.first().copy(id = "riscv/iommu/mmio/sample", name = "sample", namespace = "iommu",
            locator = RegisterLocator.Mmio(8, 32), xlens = listOf(32), fields = emptyList(), regions = emptyList())
        Catalog.validate(base.copy(registers = listOf(sample)))
        assertThrows(IllegalArgumentException::class.java) { Catalog.validate(base.copy(registers = listOf(sample.copy(locator = RegisterLocator.Mmio(9, 32))))) }
        assertThrows(IllegalArgumentException::class.java) { Catalog.validate(base.copy(registers = listOf(sample.copy(locator = RegisterLocator.Mmio(4092, 64))))) }
    }
}
