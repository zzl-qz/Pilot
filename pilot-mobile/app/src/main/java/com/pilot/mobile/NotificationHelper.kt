package com.pilot.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.pilot.mobile.transport.text
import kotlinx.serialization.json.JsonObject

/**
 * Android 原生系统通知助手：
 * - 创建高优先级待审批渠道（{@code pilot_approvals}）与默认优先级任务完成渠道（{@code pilot_completions}）；
 * - 严格在 Android 13+ 校验 {@code POST_NOTIFICATIONS} 权限后再投递，避免安全异常或静默崩坏；
 * - 将服务端 {@code /api/deliveries/mobile/claim} 返回的记录格式化为可点击直达任务的通知载荷。
 */
object NotificationHelper {
    const val CHANNEL_APPROVALS = "pilot_approvals"
    const val CHANNEL_COMPLETIONS = "pilot_completions"

    const val CATEGORY_APPROVAL = "approval"
    const val CATEGORY_COMPLETED = "completed"

    const val EXTRA_DELIVERY_ID = "pilot.notification.delivery_id"
    const val EXTRA_CATEGORY = "pilot.notification.category"
    const val EXTRA_SESSION_ID = "pilot.notification.session_id"

    private const val MAX_TITLE_CHARS = 80
    private const val MAX_BODY_CHARS = 320

    data class ActionablePayload(
        val deliveryId: String,
        val category: String,
        val channelId: String,
        val title: String,
        val body: String,
        val sessionId: String?,
        val actionLabel: String
    )

    /** 幂等创建待审批（HIGH）与任务完成（DEFAULT）系统通知渠道。 */
    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val approvals = NotificationChannel(
            CHANNEL_APPROVALS,
            "待审批提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "任务需要你的批准、输入或人工确认时立即提醒"
            enableVibration(true)
        }
        val completions = NotificationChannel(
            CHANNEL_COMPLETIONS,
            "任务完成通知",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "电脑端任务执行完成并生成结果时提醒"
        }
        manager.createNotificationChannels(listOf(approvals, completions))
    }

    /** 校验通知开关及 Android 13+（API 33+）运行时 {@code POST_NOTIFICATIONS} 权限。 */
    fun canPostNotifications(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    /** 将服务端领取到的移动端投递 JSON 格式化为可操作的通知载荷。 */
    fun formatPayload(delivery: JsonObject): ActionablePayload {
        return formatPayload(
            deliveryId = delivery.text("id"),
            outcome = delivery.text("outcome"),
            target = delivery.text("target"),
            title = delivery.text("title"),
            summary = delivery.text("summary")
        )
    }

    fun formatPayload(
        deliveryId: String,
        outcome: String,
        target: String,
        title: String,
        summary: String
    ): ActionablePayload {
        val approval = isApproval(outcome, target)
        val category = if (approval) CATEGORY_APPROVAL else CATEGORY_COMPLETED
        val channelId = if (approval) CHANNEL_APPROVALS else CHANNEL_COMPLETIONS
        val sessionId = extractSessionId(target)
        val resolvedTitle = title.trim().ifBlank {
            if (approval) "需要你的审批" else "任务已完成"
        }.take(MAX_TITLE_CHARS)
        val resolvedBody = summary.trim().ifBlank {
            if (approval) "请打开 Pilot 核对并批准待处理操作。" else "请打开 Pilot 查看任务结果与产出物。"
        }.take(MAX_BODY_CHARS)
        val actionLabel = if (approval) "立即审批" else "查看结果"
        return ActionablePayload(
            deliveryId = deliveryId.trim().ifBlank { "pilot-alert" },
            category = category,
            channelId = channelId,
            title = resolvedTitle,
            body = resolvedBody,
            sessionId = sessionId,
            actionLabel = actionLabel
        )
    }

    /** 安全发布系统通知；缺少权限时返回 {@code false} 而不抛异常。 */
    fun post(context: Context, payload: ActionablePayload): Boolean {
        if (!canPostNotifications(context)) return false
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val notificationId = payload.deliveryId.hashCode()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_DELIVERY_ID, payload.deliveryId)
            putExtra(EXTRA_CATEGORY, payload.category)
            if (!payload.sessionId.isNullOrBlank()) {
                putExtra(EXTRA_SESSION_ID, payload.sessionId)
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val action = Notification.Action.Builder(null, payload.actionLabel, pendingIntent).build()
        val notification = Notification.Builder(context, payload.channelId)
            .setSmallIcon(R.drawable.pilot_icon)
            .setContentTitle(payload.title)
            .setContentText(payload.body)
            .setStyle(Notification.BigTextStyle().bigText(payload.body))
            .setCategory(
                if (payload.category == CATEGORY_APPROVAL) Notification.CATEGORY_REMINDER
                else Notification.CATEGORY_STATUS
            )
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(action)
            .build()
        return try {
            manager.notify(notificationId, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun isApproval(outcome: String, target: String): Boolean {
        val normOutcome = outcome.trim().uppercase()
        if (normOutcome == "NEED_APPROVAL" || normOutcome == "NEED_INPUT" || normOutcome == "HANDOFF") {
            return true
        }
        return target.trim().lowercase().startsWith("mobile:$CATEGORY_APPROVAL")
    }

    private fun extractSessionId(target: String): String? {
        val parts = target.trim().split(':', limit = 3)
        if (parts.size < 3 || parts[0].lowercase() != "mobile") return null
        return parts[2].trim().ifBlank { null }
    }
}
