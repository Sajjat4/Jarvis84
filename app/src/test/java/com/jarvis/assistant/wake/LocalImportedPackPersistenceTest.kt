package com.jarvis.assistant.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalImportedPackPersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun inspectDirectory_preservesLocalImportedPackIdAndTitle() {
        val modelDir = tempFolder.newFolder("vosk-model")
        File(modelDir, "am").mkdirs()
        File(modelDir, "conf").mkdirs()
        File(modelDir, "graph").mkdirs()
        File(modelDir, "am/final.mdl").writeBytes(ByteArray(32_768) { 3 })
        File(modelDir, "conf/model.conf").writeText("--beam=10.0\n")
        File(modelDir, "graph/HCLG.fst").writeBytes(byteArrayOf(1, 2, 3, 4))

        val report = OfflineModelPersistenceManager.inspectDirectory(
            modelDir = modelDir,
            persistedModelId = "local-imported",
            persistedModelTitle = "Local: custom-bn"
        )

        assertTrue(report.isValid)
        assertEquals("local-imported", report.modelId)
        assertEquals("Local: custom-bn", report.modelTitle)
    }
}
