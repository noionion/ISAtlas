package dev.isatlas

import android.content.pm.ActivityInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class IommuFlowTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun publishedDatabaseLoadsMmioSearchDiagramRotationAndToggle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.isatlas.pcheck") { "Run this test only in the isolated verification application" }
        val database = File(context.noBackupFilesDir, "official-database.zip")
        val original = database.takeIf { it.exists() }?.readBytes()
        val prefs = context.getSharedPreferences("atlas", 0)
        val enabled = prefs.getStringSet("officialPackages", emptySet())!!.toSet()
        database.parentFile!!.mkdirs()
        val testContext = InstrumentationRegistry.getInstrumentation().context
        database.writeBytes(testContext.assets.open("iommu-database.zip").use { it.readBytes() })
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: AppViewModel
                scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java] }
                compose.waitUntil(30_000) { !model.state.value.loading }
                assertTrue(model.state.value.officialPackages.any { it.id == "iommu" })
                compose.runOnUiThread { model.enablePackage("official:iommu", true) }
                compose.waitUntil(30_000) { model.state.value.packageTogglingIds.isEmpty() }
                compose.runOnUiThread { model.clearExtensions(); model.namespace("iommu"); model.xlen(64); model.query("0x8"); model.page(0) }
                compose.onNodeWithTag("catalog-tab-CSR").performClick()
                val card = hasText("fctl") and hasText("MMIO · 寄存器")
                compose.waitUntil(10_000) { model.databaseUpdates.dismiss(); compose.onNode(card).isDisplayed() }
                compose.onNode(card).performClick()
                compose.onNodeWithTag("register-diagram").assertIsDisplayed()
                compose.onNodeWithText("偏移 +0x008 | MMIO · 32 位").assertIsDisplayed()
                compose.onAllNodes(hasText("RV32") and hasAnyAncestor(hasTestTag("register-detail-list"))).assertCountEquals(0)
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                compose.waitForIdle()
                compose.onNodeWithTag("register-diagram").assertIsDisplayed()
                scenario.onActivity { model = ViewModelProvider(it)[AppViewModel::class.java]; it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                compose.waitForIdle()
                compose.runOnUiThread { model.close(); model.query("capabilities"); model.xlen(32) }
                compose.onNodeWithTag("catalog-tab-CSR").performClick()
                val capabilities = hasText("capabilities") and hasText("MMIO · 寄存器")
                compose.waitUntil(10_000) { compose.onNode(capabilities).isDisplayed() }
                compose.onNode(capabilities).performClick()
                compose.onNodeWithText("偏移 +0x000 | MMIO · 64 位").assertIsDisplayed()
                compose.runOnUiThread { model.close(); model.enablePackage("official:iommu", false) }
                compose.waitUntil(30_000) { model.state.value.packageTogglingIds.isEmpty() }
                assertTrue(model.state.value.pack!!.registers.none { it.namespace == "iommu" })
            }
        } finally {
            if (original == null) database.delete() else database.writeBytes(original)
            prefs.edit().putStringSet("officialPackages", enabled).commit()
        }
    }

    @Test fun prepareIsolatedDemo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.isatlas.pcheck")
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("prepareDemo") == "true")
        val fixture = InstrumentationRegistry.getInstrumentation().context.assets.open("iommu-database.zip").use { it.readBytes() }
        File(context.noBackupFilesDir, "official-database.zip").writeBytes(fixture)
        context.getSharedPreferences("atlas", 0).edit().putStringSet("officialPackages", setOf("iommu")).commit()
    }
}
