package com.brouken.player.dovi;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

import com.brouken.player.audio.AudioRoutes;
import com.brouken.player.audio.SpeakerStereoDownmix;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link DefaultRenderersFactory} whose video renderer prefers the Dolby Vision decoder for Dolby
 * Vision content even when the decoder declares lower capabilities than the video.
 *
 * <p>Since Media3 1.12, Dolby Vision decoders that don't declare support for the level, size or
 * frame rate of a video are skipped in favour of the plain HEVC decoder. Many phones and tablets
 * declare Dolby Vision profile 8 only up to FHD (e.g. Lenovo Tab P12 Pro: "P8 FHD 30") while they
 * play UHD Dolby Vision fine, so with Media3 1.12 every 4K Dolby Vision video lost Dolby Vision and
 * was played as HDR10. This restores the Media3 1.11 behaviour: decoders are ordered by functional
 * support (MIME type and profile), with the Dolby Vision decoders first.
 */
public class DoviRenderersFactory extends DefaultRenderersFactory {

    /** MIME type the last video decoder was configured with, for diagnostics. */
    @Nullable
    private static volatile String lastVideoCodecMimeType;
    /** Whether the last video decoder was configured with the HEVC HDR10+ profile. */
    private static volatile boolean lastHdr10PlusProfileSet;

    private final boolean tunnelingEnabled;
    /** Extra audio processor (headphone virtual surround), first in the audio processing chain. */
    @Nullable
    private final AudioProcessor audioProcessor;
    private final boolean preferAppAudioDecoders;

    /**
     * Returns the MIME type the last video decoder was configured with, e.g. video/dolby-vision or
     * video/hevc: the same decoder name can serve both on some devices.
     */
    @Nullable
    public static String getLastVideoCodecMimeType() {
        return lastVideoCodecMimeType;
    }

    public static boolean wasHdr10PlusProfileSet() {
        return lastHdr10PlusProfileSet;
    }

    public DoviRenderersFactory(Context context, boolean tunnelingEnabled) {
        this(context, tunnelingEnabled, null);
    }

    public DoviRenderersFactory(Context context, boolean tunnelingEnabled, @Nullable AudioProcessor audioProcessor) {
        this(context, tunnelingEnabled, audioProcessor, false);
    }

    /**
     * @param preferAppAudioDecoders audio decoded by the app's decoders (FFmpeg) before the
     *                               device's ones, e.g. after a device decoder failed on the file
     */
    public DoviRenderersFactory(Context context, boolean tunnelingEnabled, @Nullable AudioProcessor audioProcessor,
                                boolean preferAppAudioDecoders) {
        super(context);
        this.tunnelingEnabled = tunnelingEnabled;
        this.audioProcessor = audioProcessor;
        this.preferAppAudioDecoders = preferAppAudioDecoders;
    }

    @SuppressLint("WrongConstant")
    @Override
    protected void buildAudioRenderers(Context context, int extensionRendererMode,
                                       MediaCodecSelector mediaCodecSelector, boolean enableDecoderFallback,
                                       AudioSink audioSink, Handler eventHandler,
                                       AudioRendererEventListener eventListener, ArrayList<Renderer> out) {
        final int start = out.size();
        super.buildAudioRenderers(context,
                preferAppAudioDecoders && extensionRendererMode != EXTENSION_RENDERER_MODE_OFF
                        ? EXTENSION_RENDERER_MODE_PREFER : extensionRendererMode,
                mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out);
        // The device decoder renderer, built the same way, but asking for a stereo mix on the
        // built-in speakers (see StereoOnSpeakersAudioRenderer). The one it replaces is never used.
        for (int i = start; i < out.size(); i++) {
            if (out.get(i).getClass() == MediaCodecAudioRenderer.class) {
                out.set(i, new StereoOnSpeakersAudioRenderer(context, getCodecAdapterFactory(), mediaCodecSelector,
                        enableDecoderFallback, eventHandler, eventListener, audioSink));
                break;
            }
        }
    }

    /**
     * Device audio decoders asked for a stereo mix when the audio plays through the built-in
     * speakers. Since API 32 Media3 asks them for all their channels, and the device then mixes
     * 5.1 / 7.1 down for the speakers itself: on some devices (a Samsung Galaxy Tab S11 Ultra with
     * One UI 9, E-AC-3) with the dialogue on the left. Asking the decoder for stereo, as most
     * players do, keeps the centre channel in the middle. Found by avikshith2609 (issue #1).
     * Headphones (with or without virtual surround), Bluetooth, USB and HDMI still get every
     * channel.
     */
    static final class StereoOnSpeakersAudioRenderer extends MediaCodecAudioRenderer {
        private final Context context;

        StereoOnSpeakersAudioRenderer(Context context, MediaCodecAdapter.Factory codecAdapterFactory,
                                      MediaCodecSelector mediaCodecSelector, boolean enableDecoderFallback,
                                      @Nullable Handler eventHandler, @Nullable AudioRendererEventListener eventListener,
                                      AudioSink audioSink) {
            super(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler,
                    eventListener, audioSink);
            this.context = context.getApplicationContext();
        }

        @Override
        protected MediaFormat getMediaFormat(Format format, String codecMimeType, int codecMaxInputSize,
                                             float codecOperatingRate) {
            final MediaFormat mediaFormat = super.getMediaFormat(format, codecMimeType, codecMaxInputSize,
                    codecOperatingRate);
            if (Build.VERSION.SDK_INT >= 32 && format.channelCount > 2
                    // IAMF picks its output layout from the outputs itself
                    && !MimeTypes.AUDIO_IAMF.equals(format.sampleMimeType)
                    && AudioRoutes.isBuiltInSpeakerRoute(context)) {
                mediaFormat.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, 2);
            }
            return mediaFormat;
        }
    }

    @Override
    protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
                                       boolean enableAudioOutputPlaybackParameters) {
        // Same as DefaultRenderersFactory, plus the app's audio processors: headphone virtual
        // surround (when on), then the stereo mix for the built-in speakers of multichannel audio
        // decoded by the app (virtual surround already outputs stereo: nothing left to do then)
        final AudioProcessor speakerStereo = new SpeakerStereoDownmix(context);
        return new DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
                .setAudioProcessors(audioProcessor != null
                        ? new AudioProcessor[]{audioProcessor, speakerStereo}
                        : new AudioProcessor[]{speakerStereo})
                .build();
    }

    @Override
    protected void buildVideoRenderers(Context context, int extensionRendererMode,
                                       MediaCodecSelector mediaCodecSelector, boolean enableDecoderFallback,
                                       Handler eventHandler, VideoRendererEventListener eventListener,
                                       long allowedVideoJoiningTimeMs, ArrayList<Renderer> out) {
        // New player: forget the decoder of the previous one (diagnostics, HDR badge)
        lastVideoCodecMimeType = null;
        lastHdr10PlusProfileSet = false;
        final int start = out.size();
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, allowedVideoJoiningTimeMs, out);
        if (tunnelingEnabled) {
            // Keep the default behaviour with tunneling, which needs tunneling capable decoders.
            return;
        }
        for (int i = start; i < out.size(); i++) {
            if (out.get(i).getClass() == MediaCodecVideoRenderer.class) {
                // Same configuration as DefaultRenderersFactory (with its default thresholds).
                final MediaCodecVideoRenderer.Builder builder = new MediaCodecVideoRenderer.Builder(context)
                        .setCodecAdapterFactory(getCodecAdapterFactory())
                        .setMediaCodecSelector(mediaCodecSelector)
                        .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                        .setEnableDecoderFallback(enableDecoderFallback)
                        .setEventHandler(eventHandler)
                        .setEventListener(eventListener)
                        .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY);
                out.set(i, new DoviVideoRenderer(builder, context));
                break;
            }
        }
    }

    static final class DoviVideoRenderer extends MediaCodecVideoRenderer {

        private final Context context;

        DoviVideoRenderer(MediaCodecVideoRenderer.Builder builder, Context context) {
            super(builder);
            this.context = context.getApplicationContext();
        }

        @Override
        protected void onCodecInitialized(String name, MediaCodecAdapter.Configuration configuration,
                                          long initializedTimestampMs, long initializationDurationMs) {
            lastVideoCodecMimeType = configuration.codecInfo.codecMimeType;
            super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs);
        }

        @Override
        protected MediaCodecAdapter.Configuration getMediaCodecConfiguration(
                MediaCodecInfo codecInfo, Format format, @Nullable MediaCrypto crypto, float codecOperatingRate) {
            final MediaCodecAdapter.Configuration configuration =
                    super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate);
            lastHdr10PlusProfileSet = false;
            if (DoviConvertingExtractorsFactory.isHdr10PlusFormat(format) && declaresHdr10PlusProfile(codecInfo)) {
                // Dolby Vision converted to HDR10+: tell the decoder to expect in-band HDR10+ metadata
                configuration.mediaFormat.setInteger(MediaFormat.KEY_PROFILE,
                        DoviDeviceSupport.HEVC_PROFILE_MAIN10_HDR10_PLUS);
                lastHdr10PlusProfileSet = true;
            }
            return configuration;
        }

        private static boolean declaresHdr10PlusProfile(MediaCodecInfo codecInfo) {
            for (android.media.MediaCodecInfo.CodecProfileLevel profileLevel : codecInfo.getProfileLevels()) {
                if (profileLevel.profile == DoviDeviceSupport.HEVC_PROFILE_MAIN10_HDR10_PLUS) {
                    return true;
                }
            }
            return false;
        }

        @Override
        protected List<MediaCodecInfo> getDecoderInfos(MediaCodecSelector mediaCodecSelector, Format format,
                                                       boolean requiresSecureDecoder)
                throws MediaCodecUtil.DecoderQueryException {
            if (MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType)
                    && DoviDeviceSupport.isDisplayDolbyVision(context)) {
                final List<MediaCodecInfo> decoderInfos = MediaCodecUtil.getDecoderInfosSoftMatch(
                        mediaCodecSelector, format, requiresSecureDecoder, /* requiresTunnelingDecoder= */ false);
                if (!decoderInfos.isEmpty()) {
                    return MediaCodecUtil.getDecoderInfosSortedByFormatSupport(context, decoderInfos, format);
                }
            }
            return super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder);
        }
    }
}
