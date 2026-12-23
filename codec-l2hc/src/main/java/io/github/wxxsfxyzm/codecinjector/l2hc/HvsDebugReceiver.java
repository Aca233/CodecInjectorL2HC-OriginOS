// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;
import io.github.wxxsfxyzm.codecinjector.core.PortRuntime;

/**
 * HVS / MBB 调试广播入口（需要 DUMP 权限且只发往蓝牙进程，极昼D）：
 * adb:
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ON
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_OFF
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MODE --ei mode 1
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ROOM --ei room 0
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_WEAR --ei wear 1  # 0..4=手动；-1=自动按设备名
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_QUAT --ef w 1 --ef x 0 --ef y 0 --ef z 0
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_ON
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_OFF
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_SET_MODE --ei mode 2
 * 以上全部可追加 --es mac AA:BB:CC:DD:EE:FF --es uuid <SPP UUID> 覆盖自动选择。
 */
final class HvsDebugReceiver {
    private static final String ACTION_PREFIX = "io.github.wxxsfxyzm.codecinjector.action.";
    private static final String HVS_ON = ACTION_PREFIX + "HVS_ON";
    private static final String HVS_OFF = ACTION_PREFIX + "HVS_OFF";
    private static final String HVS_MODE = ACTION_PREFIX + "HVS_MODE";
    private static final String HVS_ROOM = ACTION_PREFIX + "HVS_ROOM";
    private static final String HVS_WEAR = ACTION_PREFIX + "HVS_WEAR";
    private static final String HVS_QUAT = ACTION_PREFIX + "HVS_QUAT";
    private static final String HVS_TRACKING_ON = ACTION_PREFIX + "HVS_TRACKING_ON";
    private static final String HVS_TRACKING_OFF = ACTION_PREFIX + "HVS_TRACKING_OFF";
    private static final String HVS_RECONNECT_TEST = ACTION_PREFIX + "HVS_RECONNECT_TEST";
    private static final String HVS_MBB_STATUS = ACTION_PREFIX + "HVS_MBB_STATUS";
    private static final String INDHVS_SET_MODE = ACTION_PREFIX + "INDHVS_SET_MODE";

    private HvsDebugReceiver() {
    }

    static void install(final BluetoothHost host) {
        final L2hcMbbSpatial mbb = L2hcMbbSpatial.get();
        IntentFilter filter = new IntentFilter();
        filter.addAction(HVS_ON);
        filter.addAction(HVS_OFF);
        filter.addAction(HVS_MODE);
        filter.addAction(HVS_ROOM);
        filter.addAction(HVS_WEAR);
        filter.addAction(HVS_QUAT);
        filter.addAction(HVS_TRACKING_ON);
        filter.addAction(HVS_TRACKING_OFF);
        filter.addAction(HVS_RECONNECT_TEST);
        filter.addAction(HVS_MBB_STATUS);
        filter.addAction(INDHVS_SET_MODE);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null || !PortRuntime.BLUETOOTH.equals(intent.getPackage())) return;
                String action = intent.getAction();
                String mac = intent.getStringExtra("mac");
                String uuid = intent.getStringExtra("uuid");
                if (HVS_ON.equals(action)) {
                    HvsController.applySmartSpatial(ctx,
                            HvsController.mode() == 0 ? 2 : HvsController.mode(), host);
                    HvsController.sendSmartAudioState(ctx);
                } else if (HVS_OFF.equals(action)) {
                    HvsController.applySmartSpatial(ctx, 0, host);
                    HvsController.sendSmartAudioState(ctx);
                } else if (HVS_MODE.equals(action)) {
                    HvsController.debugSetMode(ctx, intent.getIntExtra("mode", 2));
                } else if (HVS_ROOM.equals(action)) {
                    HvsController.applyHvsRoom(ctx, intent.getIntExtra("room", 0));
                    HvsController.sendSmartAudioState(ctx);
                } else if (HVS_WEAR.equals(action)) {
                    HvsController.debugSetWear(ctx, host,
                            intent.getIntExtra("wear", HvsRoomMapper.DEFAULT_WEAR));
                } else if (HVS_QUAT.equals(action)) {
                    L2hcNative.nativeSetHvsQuaternion(
                            intent.getFloatExtra("w", 1.0f), intent.getFloatExtra("x", 0.0f),
                            intent.getFloatExtra("y", 0.0f), intent.getFloatExtra("z", 0.0f));
                } else if (HVS_TRACKING_ON.equals(action)) {
                    mbb.setExplicitTracking(true, mac, uuid);
                } else if (HVS_TRACKING_OFF.equals(action)) {
                    mbb.setExplicitTracking(false, null, null);
                } else if (HVS_RECONNECT_TEST.equals(action)) {
                    HvsLinkGuard.testReconnect(host);
                } else if (HVS_MBB_STATUS.equals(action)) {
                    L2hcFeature.log("stage=mbb_status " + mbb.statusLine());
                    L2hcFeature.log("stage=config " + HvsController.debugConfigLine());
                } else if (INDHVS_SET_MODE.equals(action)) {
                    int mode = intent.getIntExtra("mode", 2);
                    if (mode < 0 || mode > 2) {
                        L2hcFeature.log("stage=mbb_control event=invalid_indhvs_mode mode=" + mode);
                    } else {
                        mbb.probe(L2hcMbbProtocol.independentSetMode(mode),
                                "indhvs_set_mode_" + mode, mac, uuid);
                    }
                }
                L2hcFeature.log("stage=hvs_control action=" + action
                        + " status=" + L2hcNative.nativeHvsStatus()
                        + " mbb=" + mbb.statusLine());
            }
        }, filter, Manifest.permission.DUMP, host.handler, Context.RECEIVER_EXPORTED);
    }
}