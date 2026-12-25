// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import static io.github.wxxsfxyzm.codecinjector.l2hc.HuaweiSmartAudioBridge.*;

/**
 * 高清空间音频故障通知（HVS-Q2 从 HuaweiSmartAudioBridge 拆出，极昼D）。
 * 保持原始可划掉通知与“已通知故障码”去重语义不变。
 */
final class HvsSmartAudioNotifications {
    static final String KEY_HVS_FAULT = "hvs_fault";
    static final String KEY_HVS_FAULT_NOTIFIED = "hvs_fault_notified";
    private static final String NOTIFY_CHANNEL_ID = "codecinjector_hvs_fault";
    private static final int NOTIFY_ID = 0x48565301;

    // 蓝牙进程上报的 HVS 故障码与一次性通知状态（极昼D）。
    static volatile int hvsFault;
    static volatile int notifiedHvsFault;
    static volatile boolean pendingHvsFaultNotify;

    private HvsSmartAudioNotifications() {
    }

    static void maybeNotifyHvsFault(Context context, String reason) {
        if (context == null || spatialMode <= 0) return;
        final int fault = hvsFault;
        if (fault == 0) return;
        if (notifiedHvsFault == fault) {
            pendingHvsFaultNotify = false;
            return;
        }
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) {
                pendingHvsFaultNotify = false;
                log("stage=smart_audio_fault event=notify_no_manager reason=" + reason);
                return;
            }
            if (nm.getNotificationChannel(NOTIFY_CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        NOTIFY_CHANNEL_ID, "高清空间音频", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("高清空间音频资源加载异常提示");
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
            String text = "HVS 资源缺失或加载失败，已自动回退到非空间音频。建议卸载重装模块。";
            Notification notification = new Notification.Builder(context, NOTIFY_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("高清空间音频不可用")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .build();
            nm.notify(NOTIFY_ID, notification);
            notifiedHvsFault = fault;
            prefs(context).edit().putInt(KEY_HVS_FAULT_NOTIFIED, fault).apply();
            pendingHvsFaultNotify = false;
            log("stage=smart_audio_fault event=notify code=" + fault + " reason=" + reason);
        } catch (Throwable error) {
            pendingHvsFaultNotify = false;
            log("stage=smart_audio_fault event=notify_failed error=" + error);
        }
    }

    static void cancelHvsFaultNotification(Context context, String reason) {
        if (context == null) return;
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIFY_ID);
            log("stage=smart_audio_fault event=cancel reason=" + reason);
        } catch (Throwable error) {
            log("stage=smart_audio_fault event=cancel_failed error=" + error);
        }
    }

    static void resetHvsFaultNotification(Context context, String reason) {
        cancelHvsFaultNotification(context, reason);
        pendingHvsFaultNotify = false;
        if (notifiedHvsFault != 0) {
            notifiedHvsFault = 0;
            if (context != null) {
                prefs(context).edit().putInt(KEY_HVS_FAULT_NOTIFIED, 0).apply();
            }
        }
    }
}
