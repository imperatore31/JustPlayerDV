package com.brouken.player.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

import java.util.List;

/** Which kinds of audio outputs are connected. */
public final class AudioRoutes {

    private AudioRoutes() {
    }

    /** Whether headphones (wired, USB or Bluetooth) are connected: media audio goes to them. */
    public static boolean hasHeadphones(Context context) {
        for (AudioDeviceInfo device : getOutputs(context)) {
            if (isHeadphones(device.getType())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether an output that may play multichannel audio itself is connected (TV, AV receiver,
     * soundbar): virtual surround would replace its surround sound with a stereo mix.
     */
    public static boolean hasExternalOutput(Context context) {
        for (AudioDeviceInfo device : getOutputs(context)) {
            switch (device.getType()) {
                case AudioDeviceInfo.TYPE_HDMI:
                case AudioDeviceInfo.TYPE_HDMI_ARC:
                case AudioDeviceInfo.TYPE_HDMI_EARC:
                case AudioDeviceInfo.TYPE_LINE_ANALOG:
                case AudioDeviceInfo.TYPE_LINE_DIGITAL:
                case AudioDeviceInfo.TYPE_AUX_LINE:
                case AudioDeviceInfo.TYPE_DOCK:
                    return true;
                default:
                    break;
            }
        }
        return false;
    }

    /**
     * Whether movie audio plays through the device's own speakers, with nothing else connected
     * that it could go to (headphones, Bluetooth, USB, HDMI...). From API 33 the actual route of
     * media audio, before from the connected outputs.
     */
    public static boolean isBuiltInSpeakerRoute(Context context) {
        final AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                final List<AudioDeviceInfo> route = audioManager.getAudioDevicesForAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build());
                if (!route.isEmpty()) {
                    for (AudioDeviceInfo device : route) {
                        if (!isBuiltInSpeaker(device.getType())) {
                            return false;
                        }
                    }
                    return true;
                }
            } catch (RuntimeException e) {
                // Use the connected outputs below
            }
        }
        for (AudioDeviceInfo device : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!isBuiltIn(device.getType())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBuiltInSpeaker(int type) {
        return type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE;
    }

    /** Outputs that are part of the device: speakers, earpiece, telephony, internal routing. */
    private static boolean isBuiltIn(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
            case AudioDeviceInfo.TYPE_TELEPHONY:
            case AudioDeviceInfo.TYPE_BUS:
            case AudioDeviceInfo.TYPE_ECHO_REFERENCE:
                return true;
            default:
                return false;
        }
    }

    private static boolean isHeadphones(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            // USB-C earphones and DAC dongles often report themselves as generic USB audio devices
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_HEARING_AID:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
                return true;
            default:
                return false;
        }
    }

    private static AudioDeviceInfo[] getOutputs(Context context) {
        final AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return new AudioDeviceInfo[0];
        }
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
    }
}
