// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;
import io.github.wxxsfxyzm.codecinjector.core.PortRuntime;

/**
 * HVS 调试广播入口（需要 DUMP 权限且只发往蓝牙进程，极昼D）：
 * adb:
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ON
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_OFF
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MODE --ei mode 1
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ROOM --ei room 0
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_WEAR --ei wear 1  # 0..4=手动；-1=自动按设备名
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_QUAT --ef w 1 --ef x 0 --ef y 0 --ef z 0
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_ON
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_OFF
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_DEBUG_CANDIDATE --es mac AA:BB:CC:DD:EE:FF --es name FreeBuds\\ 6
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_DEBUG_CANDIDATE --es mac AA:BB:CC:DD:EE:FF --es name ""
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TARGET_CLEAR
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TARGET_SET --es mac AA:BB:CC:DD:EE:FF
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_A7_TLV --ei on 1  # debug 打开 A7 OS TLV（默认短帧）
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_DEBUG_WEAR --ei left 1 --ei right 0  # left<0=清除未知
 *   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_DEBUG_IMU_ABNORMAL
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
    private static final String HVS_MBB_STATUS = ACTION_PREFIX + "HVS_MBB_STATUS";
    private static final String HVS_DEBUG_CANDIDATE = ACTION_PREFIX + "HVS_DEBUG_CANDIDATE";
    private static final String HVS_TARGET_CLEAR = ACTION_PREFIX + "HVS_TARGET_CLEAR";
    private static final String HVS_TARGET_SET = ACTION_PREFIX + "HVS_TARGET_SET";
    private static final String HVS_A7_TLV = ACTION_PREFIX + "HVS_A7_TLV";
    private static final String HVS_DEBUG_WEAR = ACTION_PREFIX + "HVS_DEBUG_WEAR";
    private static final String HVS_DEBUG_IMU_ABNORMAL = ACTION_PREFIX + "HVS_DEBUG_IMU_ABNORMAL";
    private static final String INDHVS_QUERY_ABILITY = ACTION_PREFIX + "INDHVS_QUERY_ABILITY";
    private static final String INDHVS_QUERY_STATUS = ACTION_PREFIX + "INDHVS_QUERY_STATUS";
    private static final String INDHVS_SET_MODE = ACTION_PREFIX + "INDHVS_SET_MODE";
    private static final String INDHVS_SET_ROOM = ACTION_PREFIX + "INDHVS_SET_ROOM";
    private static final String HVS_A7_STATE = ACTION_PREFIX + "HVS_A7_STATE";
    private static final String HVS_FORCE_CODEC = ACTION_PREFIX + "HVS_FORCE_CODEC";

    private HvsDebugReceiver() {
    }

    static void install(final BluetoothHost host) {
        if (!BuildConfig.DEBUG) return;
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
        filter.addAction(HVS_MBB_STATUS);
        filter.addAction(HVS_DEBUG_CANDIDATE);
        filter.addAction(HVS_TARGET_CLEAR);
        filter.addAction(HVS_TARGET_SET);
        filter.addAction(HVS_A7_TLV);
        filter.addAction(HVS_DEBUG_WEAR);
        filter.addAction(HVS_DEBUG_IMU_ABNORMAL);
        filter.addAction(INDHVS_QUERY_ABILITY);
        filter.addAction(INDHVS_QUERY_STATUS);
        filter.addAction(INDHVS_SET_MODE);
        filter.addAction(INDHVS_SET_ROOM);
        filter.addAction(HVS_A7_STATE);
        filter.addAction(HVS_FORCE_CODEC);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null || !PortRuntime.BLUETOOTH.equals(intent.getPackage())) return;
                // Android 17 上 adb/shell 发来的显式广播可能拿不到 sentFromPackage（null）；
                // receiver 已要求 android.permission.DUMP，仍只允许 shell/system 级别发送。
                String sender = getSentFromPackage();
                if (sender != null && !("com.android.shell".equals(sender) || "android".equals(sender))) return;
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
                } else if (HVS_DEBUG_WEAR.equals(action)) {
                    mbb.debugInjectWear(intent.getIntExtra("left", 1),
                            intent.getIntExtra("right", 1));
                } else if (HVS_DEBUG_IMU_ABNORMAL.equals(action)) {
                    mbb.debugInjectImuAbnormal();
                } else if (INDHVS_QUERY_ABILITY.equals(action)) {
                    mbb.probe(L2hcMbbProtocol.independentAbilityQuery(),
                            "indhvs_ability", mac, uuid);
                } else if (INDHVS_QUERY_STATUS.equals(action)) {
                    mbb.probe(L2hcMbbProtocol.independentStatusQuery(),
                            "indhvs_status", mac, uuid);
                } else if (INDHVS_SET_MODE.equals(action)) {
                    int mode = intent.getIntExtra("mode", 2);
                    if (mode < 0 || mode > 2) {
                        L2hcFeature.log("stage=mbb_control event=invalid_indhvs_mode mode=" + mode);
                    } else {
                        // 走 AAC/L2HC 自动联动路径：先切 AAC 再下发 B4；关闭先发 0 再切回 L2HC（极昼D）。
                        HvsController.requestIndependentSpatialMode(host, mode, "debug_broadcast");
                    }
                } else if (INDHVS_SET_ROOM.equals(action)) {
                    int room = intent.getIntExtra("room", 0);
                    if (room < 0 || room > 3) {
                        L2hcFeature.log("stage=mbb_control event=invalid_indhvs_room room=" + room);
                    } else {
                        mbb.probe(L2hcMbbProtocol.independentSetRoom(room),
                                "indhvs_set_room_" + room, mac, uuid);
                    }
                } else if (HVS_FORCE_CODEC.equals(action)) {
                    int codec = intent.getIntExtra("codec", 1);
                    try {
                        BluetoothDevice dev = HvsTargets.activeDevice(host);
                        if (dev == null) {
                            L2hcFeature.log("stage=hvs_debug event=force_codec err=no_device");
                        } else {
                            android.bluetooth.BluetoothCodecStatus st = host.codecStatus(dev);
                            android.bluetooth.BluetoothCodecConfig picked = null;
                            if (st != null) {
                                for (android.bluetooth.BluetoothCodecConfig c
                                        : st.getCodecsSelectableCapabilities()) {
                                    if (c.getCodecType() == codec) { picked = c; break; }
                                }
                            }
                            if (picked == null) {
                                L2hcFeature.log("stage=hvs_debug event=force_codec err=not_selectable codec=" + codec);
                            } else {
                                host.setCodecConfigPreference(dev,
                                        BluetoothHost.codecConfigWithPriority(picked,
                                                picked.getSampleRate(), 1300000));
                                L2hcFeature.log("stage=hvs_debug event=force_codec codec=" + codec
                                        + " addr=" + dev.getAddress());
                            }
                        }
                    } catch (Throwable err) {
                        L2hcFeature.log("stage=hvs_debug event=force_codec_error err=" + err);
                    }
                } else if (HVS_A7_STATE.equals(action)) {
                    int state = intent.getIntExtra("state", 0);
                    int[] ver = HvsMbbClient.resolvedOsVersion();
                    mbb.probe(L2hcMbbProtocol.spatialStatusSync(state, true, ver[0], ver[1]),
                            "a7_state_" + state, mac, uuid);
                } else if (HVS_A7_TLV.equals(action)) {
                    mbb.setA7IncludeOsTlv(intent.getIntExtra("on", 0) != 0);
                } else if (HVS_MBB_STATUS.equals(action)) {
                    L2hcFeature.log("stage=mbb_status " + mbb.statusLine());
                    L2hcFeature.log("stage=config " + HvsController.debugConfigLine());
                } else if (HVS_DEBUG_CANDIDATE.equals(action)) {
                    String name = intent.getStringExtra("name");
                    HvsTargets.setDebugCandidateOverride(mac, name);
                    L2hcFeature.log("stage=hvs_debug event=candidate_override addr=" + mac
                            + " name=" + (name == null ? "" : name));
                } else if (HVS_TARGET_CLEAR.equals(action)) {
                    HvsController.clearTarget("debug_broadcast");
                } else if (HVS_TARGET_SET.equals(action)) {
                    String targetMac = HvsTargets.normalizeAddr(mac);
                    BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                    if (targetMac != null && adapter != null) {
                        HvsController.reclaimTarget(adapter.getRemoteDevice(targetMac),
                                "debug_broadcast");
                    } else {
                        L2hcFeature.log("stage=hvs_target event=reclaim_skip reason=bad_mac");
                    }
                }
                L2hcFeature.log("stage=hvs_control action=" + action
                        + " status=" + L2hcNative.nativeHvsStatus()
                        + " mbb=" + mbb.statusLine());
            }
        }, filter, Manifest.permission.DUMP, host.handler, Context.RECEIVER_EXPORTED);
    }
}