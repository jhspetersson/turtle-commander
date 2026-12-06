package io.github.jhspetersson.turtlecommander.settings

import com.intellij.openapi.application.ApplicationManager
import io.github.jhspetersson.turtlecommander.TurtleIntegrationTestCase
import io.github.jhspetersson.turtlecommander.util.formatSize
import java.util.concurrent.CopyOnWriteArrayList

class ThumbnailCacheSizeOffEdtTest : TurtleIntegrationTestCase() {

    fun `test cache size is measured off the EDT and shown when ready`() {
        val onEdt = CopyOnWriteArrayList<Boolean>()
        val configurable = TurtleCommanderConfigurable(project) {
            onEdt.add(ApplicationManager.getApplication().isDispatchThread)
            2048L
        }
        try {
            configurable.createComponent()
            val label = configurable.thumbnailCacheSizeLabel!!
            waitFor("cache size label") { label.text == formatSize(2048L) }
            assertEquals(listOf(false), onEdt)
        } finally {
            configurable.disposeUIResources()
        }
    }

}
