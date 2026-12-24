// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;

/** 探测模块广播命令协议（adb，需 android.permission.DUMP）。 */
final class ProbeCommands {
    static final String PREFIX = "io.github.wxxsfxyzm.codecinjector.probe.action.";
    static final String SNAPSHOT = PREFIX + "SNAPSHOT";
    static final String BT_SNAPSHOT = PREFIX + "BT_SNAPSHOT";
    static final String MBB_SPATIAL_QUERY = PREFIX + "MBB_SPATIAL_QUERY";
    static final String MBB_INDHVS_STATUS = PREFIX + "MBB_INDHVS_STATUS";
    static final String MBB_INDHVS_ABILITY = PREFIX + "MBB_INDHVS_ABILITY";
    static final String MBB_INDHVS_SET_MODE = PREFIX + "MBB_INDHVS_SET_MODE";
    static final String MBB_INDHVS_SET_ROOM = PREFIX + "MBB_INDHVS_SET_ROOM";
    static final String MBB_FEATURE_STATUS = PREFIX + "MBB_FEATURE_STATUS";
    static final String MBB_FEATURE_SWEEP = PREFIX + "MBB_FEATURE_SWEEP";
    static final String MBB_RAW_SEND = PREFIX + "MBB_RAW_SEND";
    static final String SA_FEATURE_DUMP = PREFIX + "SA_FEATURE_DUMP";

    interface Handler {
        void onProbeCommand(Context context, String action, Intent intent);
    }

    private ProbeCommands() {
    }

    static void register(Context context, Handler handler, android.os.Handler callbackHandler) {
        if (context == null) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(SNAPSHOT);
        filter.addAction(BT_SNAPSHOT);
        filter.addAction(MBB_SPATIAL_QUERY);
        filter.addAction(MBB_INDHVS_STATUS);
        filter.addAction(MBB_INDHVS_ABILITY);
        filter.addAction(MBB_INDHVS_SET_MODE);
        filter.addAction(MBB_INDHVS_SET_ROOM);
        filter.addAction(MBB_FEATURE_STATUS);
        filter.addAction(MBB_FEATURE_SWEEP);
        filter.addAction(MBB_RAW_SEND);
        filter.addAction(SA_FEATURE_DUMP);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                ProbeLog.info("event=command action=" + action
                        + " target_package=" + intent.getPackage());
                try {
                    handler.onProbeCommand(ctx, action, intent);
                } catch (Throwable error) {
                    ProbeLog.error("event=command_error action=" + action + " err=" + error);
                }
            }
        };
        try {
            context.registerReceiver(receiver, filter, Manifest.permission.DUMP,
                    callbackHandler, Context.RECEIVER_EXPORTED);
            ProbeLog.info("event=receiver_registered");
        } catch (Throwable error) {
            ProbeLog.error("event=receiver_register_failed err=" + error);
        }
    }

    static boolean isMbbQueryAction(String action) {
        return MBB_SPATIAL_QUERY.equals(action)
                || MBB_INDHVS_STATUS.equals(action)
                || MBB_INDHVS_ABILITY.equals(action)
                || MBB_FEATURE_STATUS.equals(action)
                || MBB_INDHVS_SET_MODE.equals(action)
                || MBB_INDHVS_SET_ROOM.equals(action);
    }
}