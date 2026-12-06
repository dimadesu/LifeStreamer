/*
 * Copyright (C) 2022 Thibault B.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dimadesu.lifestreamer.services.utils

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat

/**
 * Helper class to create and manage notifications.
 * Only use for screen recording service that is why the permission error is suppressed.
 */
@Suppress("NotificationPermission")
class NotificationUtils(
    private val service: Service,
    private val channelId: String,
    private val notificationId: Int
) {
    private val notificationManager: NotificationManager by lazy {
        service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    fun notify(notification: Notification) {
        notificationManager.notify(notificationId, notification)
    }

    fun createNotificationChannel(
        @StringRes nameResourceId: Int,
        @StringRes descriptionResourceId: Int,
        importance: Int = NotificationManager.IMPORTANCE_HIGH // Changed from DEFAULT to HIGH
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager =
                service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val name = service.getString(nameResourceId)

            val existing = notificationManager.getNotificationChannel(channelId)

            // If the channel exists and is already silent/low-importance, keep it.
            // Otherwise (it exists with a sound or high importance), delete and
            // recreate it as silent. This avoids clearing user prefs unnecessarily.
            var shouldRecreate = true
            if (existing != null) {
                val hasSound = existing.sound != null
                val hasVibration = existing.vibrationPattern != null
                val isLoud = existing.importance > NotificationManager.IMPORTANCE_LOW
                if (!hasSound && !hasVibration && !isLoud) {
                    shouldRecreate = false
                }
            }

            if (shouldRecreate && existing != null) {
                notificationManager.deleteNotificationChannel(channelId)
            }

            // If channel didn't exist or we decided to recreate, create silent channel.
            if (existing == null || shouldRecreate) {
                val silentImportance = NotificationManager.IMPORTANCE_MIN
                val channel = NotificationChannel(
                    channelId,
                    name,
                    silentImportance
                ).apply {
                    setShowBadge(true)
                    enableVibration(false)
                    enableLights(false)
                    setSound(null, null)
                    vibrationPattern = null
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    if (descriptionResourceId != 0) {
                        description = service.getString(descriptionResourceId)
                    }
                }

                notificationManager.createNotificationChannel(channel)
            }
        }
    }

    /**
     * Create a service-style notification that includes common actions used by
     * the streaming service (Start/Stop, Mute/Unmute, Exit) and consistent
     * foreground attributes. The PendingIntents are provided by the caller so
     * this utility remains stateless.
     *
     * The notification is always ongoing because the service stays in the
     * foreground from onCreate() until Exit. On Android 13 and below this
     * prevents user dismissal; on Android 14+ the system lets users swipe it
     * away, which we intentionally respect (Exit stays available in-app).
     */
    fun createServiceNotification(
        title: String?,
        content: String?,
        @DrawableRes iconResourceId: Int,
        showStart: Boolean,
        showStop: Boolean,
        startPending: PendingIntent?,
        stopPending: PendingIntent?,
        muteLabel: String,
        mutePending: PendingIntent?,
        exitPending: PendingIntent?,
        openPending: PendingIntent?
    ): Notification {
        val builder = NotificationCompat.Builder(service, channelId).apply {
            setSmallIcon(iconResourceId)
            // Avoid duplicating the app label in the expanded view. If the
            // provided title differs from the application label, use it as the
            // contentTitle. Otherwise omit the contentTitle (the system header
            // will already show the app name) and put the status/bitrate into
            // contentText.
            val appLabel = try { service.applicationInfo.loadLabel(service.packageManager).toString() } catch (_: Throwable) { null }
            if (appLabel != null && title != null && title == appLabel) {
                // App label equals provided title: avoid setting contentTitle to
                // prevent duplication; show status/content in the secondary line.
                content?.let { setContentText(it) }
            } else {
                // Either no app label was found or the provided title differs;
                // use provided title as the contentTitle and put status in
                // contentText when present.
                val primary = title ?: content
                primary?.let { setContentTitle(it) }
                if (content != null && content != primary) setContentText(content)
            }
            setContentIntent(openPending)

            priority = NotificationCompat.PRIORITY_HIGH
            setOngoing(true)
            setAutoCancel(false)
            setShowWhen(true)
            setCategory(NotificationCompat.CATEGORY_SERVICE)
            setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            setLocalOnly(true)

            if (showStop && stopPending != null) addAction(iconResourceId, "Stop", stopPending)
            if (showStart && startPending != null) addAction(iconResourceId, "Start", startPending)
            // Always include mute and exit actions where provided
            if (mutePending != null) addAction(iconResourceId, muteLabel, mutePending)
            if (exitPending != null) addAction(iconResourceId, service.getString(com.dimadesu.lifestreamer.R.string.service_notification_action_exit), exitPending)

            setOnlyAlertOnce(true)
            setSound(null)
            setVibrate(null)
            setLights(0, 0, 0)
            setDefaults(0)
        }

        return builder.build()
    }
}