package com.brouken.player.audio;

import android.content.Context;

import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;

/**
 * Mixes 3 to 8 channel audio to stereo when it plays through the device's own speakers, with the
 * centre channel (the dialogue) split equally between left and right.
 *
 * <p>Multichannel audio decoded by the app (e.g. TrueHD or DTS with the FFmpeg decoders) is
 * otherwise mixed down by the device, and on some devices (a Samsung Galaxy Tab S11 Ultra with One
 * UI 9) the dialogue then comes out of the left side. Found by avikshith2609 (issue #1).
 *
 * <p>Headphones, Bluetooth, USB and HDMI outputs are left alone. The output is checked when the
 * audio format is configured; the player is restarted when it changes during playback.
 */
public final class SpeakerStereoDownmix extends BaseAudioProcessor {

    private static final float MINUS_3_DB = 0.7071f;
    private static final float LIMITER_THRESHOLD = 0.98f;
    private static final double LIMITER_RELEASE_SECONDS = 0.1;

    private final Context context;
    private float[] gainsLeft = new float[0];
    private float[] gainsRight = new float[0];
    private float[] frame = new float[0];
    private float limiterEnvelope;
    private float limiterRelease;

    public SpeakerStereoDownmix(Context context) {
        this.context = context.getApplicationContext();
    }

    /**
     * Left and right gains of each channel, in the Android channel order Media3 uses for that
     * number of channels: 3 FL FR FC, 4 FL FR BL BR, 5 FL FR FC BL BR, 6 FL FR FC LFE BL BR,
     * 7 FL FR FC LFE BL BR BC, 8 FL FR FC LFE BL BR SL SR. Centre and surrounds at -3 dB, LFE left
     * out (speakers can't play it), like the usual stereo mixes (ITU-R BS.775, Dolby Lo/Ro).
     *
     * @return {left gains, right gains}, or null for other channel counts
     */
    static float[][] stereoGains(int channelCount) {
        // Roles: 0 front left, 1 front right, 2 centre, 3 LFE, 4 left surround, 5 right surround,
        // 6 back centre
        final int[] roles;
        switch (channelCount) {
            case 3: roles = new int[]{0, 1, 2}; break;
            case 4: roles = new int[]{0, 1, 4, 5}; break;
            case 5: roles = new int[]{0, 1, 2, 4, 5}; break;
            case 6: roles = new int[]{0, 1, 2, 3, 4, 5}; break;
            case 7: roles = new int[]{0, 1, 2, 3, 4, 5, 6}; break;
            case 8: roles = new int[]{0, 1, 2, 3, 4, 5, 4, 5}; break;
            default: return null;
        }
        final float[] left = new float[channelCount];
        final float[] right = new float[channelCount];
        for (int c = 0; c < channelCount; c++) {
            switch (roles[c]) {
                case 0: left[c] = 1f; break;
                case 1: right[c] = 1f; break;
                case 2: left[c] = MINUS_3_DB; right[c] = MINUS_3_DB; break;
                case 4: left[c] = MINUS_3_DB; break;
                case 5: right[c] = MINUS_3_DB; break;
                case 6: left[c] = 0.5f; right[c] = 0.5f; break;
                default: break; // LFE
            }
        }
        return new float[][]{left, right};
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            return AudioFormat.NOT_SET;
        }
        if (stereoGains(inputAudioFormat.channelCount) == null || !AudioRoutes.isBuiltInSpeakerRoute(context)) {
            return AudioFormat.NOT_SET;
        }
        return new AudioFormat(inputAudioFormat.sampleRate, 2, inputAudioFormat.encoding);
    }

    @Override
    protected void onFlush(StreamMetadata streamMetadata) {
        limiterEnvelope = 0f;
        if (!isActive()) {
            return;
        }
        final float[][] gains = stereoGains(inputAudioFormat.channelCount);
        gainsLeft = gains[0];
        gainsRight = gains[1];
        frame = new float[inputAudioFormat.channelCount];
        limiterRelease = (float) Math.exp(-1.0 / (LIMITER_RELEASE_SECONDS * inputAudioFormat.sampleRate));
    }

    @Override
    protected void onReset() {
        gainsLeft = new float[0];
        gainsRight = new float[0];
        frame = new float[0];
        limiterEnvelope = 0f;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        final int channelCount = inputAudioFormat.channelCount;
        final int frames = inputBuffer.remaining() / inputAudioFormat.bytesPerFrame;
        final boolean pcmFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT;
        final ByteBuffer output = replaceOutputBuffer(frames * outputAudioFormat.bytesPerFrame);
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < channelCount; c++) {
                frame[c] = pcmFloat ? inputBuffer.getFloat() : inputBuffer.getShort() / 32768f;
            }
            float left = mix(frame, gainsLeft);
            float right = mix(frame, gainsRight);
            // Peak limiter: instant attack, smooth release, so loud passages don't clip
            final float peak = Math.max(Math.abs(left), Math.abs(right));
            limiterEnvelope = Math.max(peak, limiterEnvelope * limiterRelease);
            if (limiterEnvelope > LIMITER_THRESHOLD) {
                final float gain = LIMITER_THRESHOLD / limiterEnvelope;
                left *= gain;
                right *= gain;
            }
            if (pcmFloat) {
                output.putFloat(left);
                output.putFloat(right);
            } else {
                output.putShort(toShort(left));
                output.putShort(toShort(right));
            }
        }
        inputBuffer.position(inputBuffer.limit());
        output.flip();
    }

    static float mix(float[] frame, float[] gains) {
        float sum = 0f;
        for (int c = 0; c < gains.length; c++) {
            sum += frame[c] * gains[c];
        }
        return sum;
    }

    private static short toShort(float sample) {
        final float scaled = sample * 32768f;
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(scaled)));
    }
}
