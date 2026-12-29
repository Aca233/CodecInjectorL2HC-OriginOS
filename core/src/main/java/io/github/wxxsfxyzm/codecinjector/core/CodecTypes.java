package io.github.wxxsfxyzm.codecinjector.core;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothCodecType;
import android.os.Parcel;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Framework-side codec types for the module's vendor codecs. */
final class CodecTypes {
    private static final String TAG = "CodecInjector";

    private CodecTypes() {
    }

    /**
     * BluetoothCodecType.createFromType only knows the built-in codecs; codec configs built from a
     * vendor codec's int type (the stack, Settings' config store) need it to return that codec.
     */
    static void installCreateFromType(XposedInterface xposed, List<CodecInfo> codecs) {
        Map<Integer, BluetoothCodecType> types = new HashMap<>();
        for (CodecInfo codec : codecs) types.put(codec.index, create(codec));
        try {
            Method method = BluetoothCodecType.class.getDeclaredMethod("createFromType", int.class);
            xposed.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothCodecType type = types.get(((Number) chain.getArg(0)).intValue());
                        return type != null ? type : chain.proceed();
                    });
            Log.w(TAG, "stage=codec_type installed=" + types.size());
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=codec_type error=" + error.getClass().getSimpleName());
        }
    }

    /**
     * Static BluetoothCodecConfig.getCodecName(int) only knows built-in names (for example index 5
     * prints "LC3" on Android 17). Return our vendor codec display name when the index matches.
     */
    static void installCodecName(XposedInterface xposed, List<CodecInfo> codecs) {
        Map<Integer, String> names = new HashMap<>();
        for (CodecInfo codec : codecs) names.put(codec.index, codec.name);
        try {
            Method method = BluetoothCodecConfig.class.getDeclaredMethod("getCodecName", int.class);
            xposed.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String name = names.get(((Number) chain.getArg(0)).intValue());
                        return name != null ? name : chain.proceed();
                    });
            Log.w(TAG, "stage=codec_name installed=" + names.size());
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=codec_name error=" + error.getClass().getSimpleName());
        }
    }

    /**
     * Routes our software-encoded vendor codecs to the AOSP software Bluetooth HAL:
     * - On HyperOS: sets BluetoothCodecConfig.mEncoderFormat to 0x7f000000 when parceling
     *   BluetoothCodecStatus out of com.android.bluetooth.
     * - On OriginOS 7 / AOSP (no mEncoderFormat field): rewrites the parceled BluetoothCodecType's
     *   codecId to CODEC_ID_OPUS (0x0100e0ffL) while keeping nativeCodecType and codecName intact,
     *   so AudioService maps it to AUDIO_FORMAT_OPUS (not in MTK offload HAL) and opens SW A2DP.
     */
    static void installStatusEncoderFormat(XposedInterface xposed, List<CodecInfo> codecs) {
        try {
            Field encoderFormat = BluetoothCodecConfig.class.getDeclaredField("mEncoderFormat");
            encoderFormat.setAccessible(true);
            Method writeStatus = BluetoothCodecStatus.class.getDeclaredMethod(
                    "writeToParcel", Parcel.class, int.class);
            xposed.hook(writeStatus).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothCodecStatus status = (BluetoothCodecStatus) chain.getThisObject();
                        BluetoothCodecConfig config = status.getCodecConfig();
                        if (!ours(config, codecs)) return chain.proceed();
                        synchronized (config) {
                            int saved = encoderFormat.getInt(config);
                            encoderFormat.setInt(config, 0x7f000000);
                            try {
                                return chain.proceed();
                            } finally {
                                encoderFormat.setInt(config, saved);
                            }
                        }
                    });
            Log.w(TAG, "stage=codec_status_type installed=1 mode=encoder_format");
            return;
        } catch (NoSuchFieldException ignored) {
            // OriginOS / AOSP Android 17 has no mEncoderFormat: fall back to parcel Opus SW routing.
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=codec_status_type error=" + error.getClass().getSimpleName());
            return;
        }
        installParcelOpusSwRouting(xposed, codecs);
    }

    private static void installParcelOpusSwRouting(XposedInterface xposed, List<CodecInfo> codecs) {
        try {
            Field nativeTypeField = BluetoothCodecType.class.getDeclaredField("mNativeCodecType");
            Field codecIdField = BluetoothCodecType.class.getDeclaredField("mCodecId");
            Field codecNameField = BluetoothCodecType.class.getDeclaredField("mCodecName");
            nativeTypeField.setAccessible(true);
            codecIdField.setAccessible(true);
            codecNameField.setAccessible(true);
            Method writeType = BluetoothCodecType.class.getDeclaredMethod(
                    "writeToParcel", Parcel.class, int.class);
            xposed.hook(writeType).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        Parcel dest = (Parcel) chain.getArg(0);
                        if (self == null || dest == null) return chain.proceed();
                        int nativeType = nativeTypeField.getInt(self);
                        long codecId = codecIdField.getLong(self);
                        String codecName = (String) codecNameField.get(self);
                        if (matchesAny(nativeType, codecId, codecName, codecs)) {
                            dest.writeInt(nativeType);
                            dest.writeLong(OriginOsCompat.CODEC_ID_OPUS);
                            dest.writeString(codecName);
                            return null;
                        }
                        return chain.proceed();
                    });
            Log.w(TAG, "stage=codec_status_type installed=1 mode=parcel_opus_sw");
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=codec_status_type mode=parcel_opus_sw error="
                    + error.getClass().getSimpleName());
        }
    }

    private static boolean matchesAny(int nativeType, long codecId, String codecName,
            List<CodecInfo> codecs) {
        for (CodecInfo codec : codecs) {
            if (codec.matchesRaw(nativeType, codecId, codecName)) return true;
        }
        return false;
    }

    private static boolean ours(BluetoothCodecConfig config, List<CodecInfo> codecs) {
        for (CodecInfo codec : codecs) if (codec.matches(config)) return true;
        return false;
    }

    private static BluetoothCodecType create(CodecInfo codec) {
        // The constructor is hidden; the Parcelable form is (native type, codec ID, name).
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInt(codec.index);
            parcel.writeLong(codec.codecId);
            parcel.writeString(codec.name);
            parcel.setDataPosition(0);
            return BluetoothCodecType.CREATOR.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }
}
