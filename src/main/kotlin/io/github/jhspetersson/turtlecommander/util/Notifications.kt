package io.github.jhspetersson.turtlecommander.util

import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project

internal fun turtleNotification(content: String, type: NotificationType, title: String = ""): Notification =
    NotificationGroupManager.getInstance()
        .getNotificationGroup("Turtle Commander")
        .createNotification(title, content, type)

internal fun notifyTurtle(project: Project?, content: String, type: NotificationType, title: String = "") {
    turtleNotification(content, type, title).notify(project)
}
