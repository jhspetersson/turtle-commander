package io.github.jhspetersson.turtlecommander

import com.intellij.notification.Notification
import com.intellij.notification.NotificationsManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.jhspetersson.turtlecommander.model.FileEntry
import io.github.jhspetersson.turtlecommander.service.FileManagerStateService
import io.github.jhspetersson.turtlecommander.ui.FileManagerPanel
import io.github.jhspetersson.turtlecommander.ui.FileTab
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

abstract class TurtleIntegrationTestCase : BasePlatformTestCase() {

    protected open fun waitFailureDetails(): String = ""

    protected fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MILLIS
        while (true) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            if (condition()) return
            if (System.currentTimeMillis() > deadline) break
            Thread.sleep(50)
        }
        val details = waitFailureDetails()
        fail("Timed out waiting for $description" + if (details.isEmpty()) "" else "; $details")
    }

    protected fun tableNames(tab: FileTab): List<String> =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it)?.name }

    protected fun entryNamed(tab: FileTab, name: String): FileEntry =
        (0 until tab.tableModel.rowCount).mapNotNull { tab.tableModel.getEntryAt(it) }.first { it.name == name }

    protected fun notifications(): List<Notification> =
        NotificationsManager.getNotificationsManager().getNotificationsOfType(Notification::class.java, project).toList()

    protected fun newPanel(
        root: Path,
        parent: Disposable?,
        stateService: FileManagerStateService = project.service(),
    ): FileManagerPanel {
        val panel = FileManagerPanel(project = project, initialPath = root, otherPanelPathProvider = { root })
        if (parent != null) panel.parentDisposable = parent
        panel.restoreState(FileManagerStateService.PanelState(), stateService)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        return panel
    }

    private companion object {
        const val WAIT_MILLIS = 30_000L
    }
}

fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, data) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

fun tarBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    TarArchiveOutputStream(out).use { tar ->
        for ((name, data) in entries) {
            val entry = TarArchiveEntry(name)
            entry.size = data.size.toLong()
            tar.putArchiveEntry(entry)
            tar.write(data)
            tar.closeArchiveEntry()
        }
    }
    return out.toByteArray()
}
