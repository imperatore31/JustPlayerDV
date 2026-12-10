package com.brouken.player;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.net.Uri;
import android.preference.PreferenceManager;

import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.ui.AspectRatioFrameLayout;

import com.brouken.player.audio.HesuviResponses;
import com.brouken.player.audio.RoomModel;
import com.brouken.player.audio.RoomParams;
import com.brouken.player.dovi.DoviDeviceSupport;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;

class Prefs {
    // Previously used
    // private static final String PREF_KEY_AUDIO_TRACK = "audioTrack";
    // private static final String PREF_KEY_AUDIO_TRACK_FFMPEG = "audioTrackFfmpeg";
    // private static final String PREF_KEY_SUBTITLE_TRACK = "subtitleTrack";

    private static final String PREF_KEY_MEDIA_URI = "mediaUri";
    private static final String PREF_KEY_MEDIA_TYPE = "mediaType";
    private static final String PREF_KEY_BRIGHTNESS = "brightness";
    private static final String PREF_KEY_FIRST_RUN = "firstRun";
    private static final String PREF_KEY_SUBTITLE_URI = "subtitleUri";

    private static final String PREF_KEY_AUDIO_TRACK_ID = "audioTrackId";
    private static final String PREF_KEY_SUBTITLE_TRACK_ID = "subtitleTrackId";
    private static final String PREF_KEY_RESIZE_MODE = "resizeMode";
    private static final String PREF_KEY_ORIENTATION = "orientation";
    private static final String PREF_KEY_SCALE = "scale";
    private static final String PREF_KEY_SCOPE_URI = "scopeUri";
    private static final String PREF_KEY_ASK_SCOPE = "askScope";
    private static final String PREF_KEY_AUTO_PIP = "autoPiP";
    private static final String PREF_KEY_TUNNELING = "tunneling";
    private static final String PREF_KEY_SKIP_SILENCE = "skipSilence";
    private static final String PREF_KEY_FRAMERATE_MATCHING = "frameRateMatching";
    private static final String PREF_KEY_REPEAT_TOGGLE = "repeatToggle";
    private static final String PREF_KEY_SPEED = "speed";
    private static final String PREF_KEY_FILE_ACCESS = "fileAccess";
    private static final String PREF_KEY_DECODER_PRIORITY = "decoderPriority";
    private static final String PREF_KEY_MAP_DV7 = "mapDV7ToHevc";
    static final String PREF_KEY_CONVERT_DV7 = "convertDV7ToP81";
    static final String PREF_KEY_CONVERT_DV_HDR10PLUS = "convertDVToHdr10Plus";
    private static final String PREF_KEY_DV_DIAGNOSTICS = "dvDiagnostics";
    private static final String PREF_KEY_HDR_BADGE = "hdrBadge";
    private static final String PREF_KEY_HDR_BRIGHTNESS = "hdrBrightness";
    private static final String PREF_KEY_LANGUAGE_AUDIO = "languageAudio";
    private static final String PREF_KEY_SUBTITLE_STYLE_EMBEDDED = "subtitleStyleEmbedded";
    private static final String PREF_KEY_SUBTITLE_STYLE_BOLD = "subtitleStyleBold";
    private static final String PREF_KEY_VIRTUAL_SURROUND = "virtualSurround";
    /** Previously used: the room chosen among presets and imported HeSuVi files (up to 1.0.50). */
    private static final String PREF_KEY_VIRTUAL_SURROUND_ROOM = "virtualSurroundRoom";
    private static final String PREF_KEY_VIRTUAL_SURROUND_DIALOGUE = "virtualSurroundDialogue";
    private static final String PREF_KEY_VIRTUAL_SURROUND_CUSTOM = "virtualSurroundCustom";

    public static final String TRACK_DEFAULT = "default";
    public static final String TRACK_DEVICE = "device";

    final Context mContext;
    final SharedPreferences mSharedPreferences;

    public Uri mediaUri;
    public Uri subtitleUri;
    public Uri scopeUri;
    public String mediaType;
    public int resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT;
    public Utils.Orientation orientation = Utils.Orientation.UNSPECIFIED;
    public float scale = 1.f;
    public float speed = 1.f;

    public String subtitleTrackId;
    public String audioTrackId;

    public int brightness = -1;
    public boolean firstRun = true;
    public boolean askScope = true;
    public boolean autoPiP = false;

    public boolean tunneling = false;
    public boolean skipSilence = false;
    public boolean frameRateMatching = false;
    public boolean repeatToggle = false;
    public String fileAccess = "auto";
    public int decoderPriority = DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON;
    public boolean mapDV7ToHevc = false;
    public boolean convertDV7ToP81 = false;
    public boolean convertDVToHdr10Plus = false;
    public boolean dvDiagnostics = false;
    public boolean hdrBadge = true;
    public boolean hdrBrightness = true;
    public String languageAudio = TRACK_DEVICE;
    public boolean subtitleStyleEmbedded = true;
    public boolean subtitleStyleBold = false;
    public boolean virtualSurround = false;
    static final int DEFAULT_VIRTUAL_SURROUND_DIALOGUE = 3;
    /** Dialogue boost of the virtual surround, dB (virtual room only). */
    public int virtualSurroundDialogue = DEFAULT_VIRTUAL_SURROUND_DIALOGUE;
    /** The built-in virtual room, as tuned by the listener. */
    public RoomParams virtualSurroundCustom = RoomParams.DEFAULT;

    private LinkedHashMap positions;

    public boolean persistentMode = true;
    public long nonPersitentPosition = -1L;

    public Prefs(Context context) {
        mContext = context;
        mSharedPreferences = PreferenceManager.getDefaultSharedPreferences(context);
        initDefaults(mSharedPreferences, context);
        loadSavedPreferences();
        loadPositions();
    }

    private void loadSavedPreferences() {
        if (mSharedPreferences.contains(PREF_KEY_MEDIA_URI))
            mediaUri = Uri.parse(mSharedPreferences.getString(PREF_KEY_MEDIA_URI, null));
        if (mSharedPreferences.contains(PREF_KEY_MEDIA_TYPE))
            mediaType = mSharedPreferences.getString(PREF_KEY_MEDIA_TYPE, null);
        brightness = mSharedPreferences.getInt(PREF_KEY_BRIGHTNESS, brightness);
        firstRun = mSharedPreferences.getBoolean(PREF_KEY_FIRST_RUN, firstRun);
        if (mSharedPreferences.contains(PREF_KEY_SUBTITLE_URI))
            subtitleUri = Uri.parse(mSharedPreferences.getString(PREF_KEY_SUBTITLE_URI, null));
        if (mSharedPreferences.contains(PREF_KEY_AUDIO_TRACK_ID))
            audioTrackId = mSharedPreferences.getString(PREF_KEY_AUDIO_TRACK_ID, audioTrackId);
        if (mSharedPreferences.contains(PREF_KEY_SUBTITLE_TRACK_ID))
            subtitleTrackId = mSharedPreferences.getString(PREF_KEY_SUBTITLE_TRACK_ID, subtitleTrackId);
        if (mSharedPreferences.contains(PREF_KEY_RESIZE_MODE))
            resizeMode = mSharedPreferences.getInt(PREF_KEY_RESIZE_MODE, resizeMode);
        orientation = Utils.Orientation.values()[mSharedPreferences.getInt(PREF_KEY_ORIENTATION, orientation.value)];
        scale = mSharedPreferences.getFloat(PREF_KEY_SCALE, scale);
        if (mSharedPreferences.contains(PREF_KEY_SCOPE_URI))
            scopeUri = Uri.parse(mSharedPreferences.getString(PREF_KEY_SCOPE_URI, null));
        askScope = mSharedPreferences.getBoolean(PREF_KEY_ASK_SCOPE, askScope);
        speed = mSharedPreferences.getFloat(PREF_KEY_SPEED, speed);
        loadUserPreferences();
    }

    /**
     * Enables the Dolby Vision profile 7 to 8.1 conversion by default on devices whose Dolby Vision
     * decoder supports profile 8 but not profile 7, and the Dolby Vision to HDR10+ conversion on
     * devices with HDR10+ but without Dolby Vision.
     */
    static void initDefaults(SharedPreferences sharedPreferences, Context context) {
        if (!sharedPreferences.contains(PREF_KEY_CONVERT_DV7)) {
            sharedPreferences.edit()
                    .putBoolean(PREF_KEY_CONVERT_DV7, DoviDeviceSupport.get().isConversionUseful())
                    .apply();
        }
        // Dolby Vision -> HDR10+ on devices without Dolby Vision but with HDR10+ (e.g. Samsung, Pixel)
        if (!sharedPreferences.contains(PREF_KEY_CONVERT_DV_HDR10PLUS)) {
            sharedPreferences.edit()
                    .putBoolean(PREF_KEY_CONVERT_DV_HDR10PLUS,
                            DoviDeviceSupport.get().isHdr10PlusConversionUseful(context))
                    .apply();
        }
        // Imported HeSuVi files are no longer used (up to 1.0.50): remove them
        if (sharedPreferences.contains(PREF_KEY_VIRTUAL_SURROUND_ROOM)) {
            sharedPreferences.edit().remove(PREF_KEY_VIRTUAL_SURROUND_ROOM).apply();
            final File[] files = new File(context.getFilesDir(), "hesuvi").listFiles();
            if (files != null) {
                for (File file : files) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            new File(context.getFilesDir(), "hesuvi").delete();
        }
    }

    public void loadUserPreferences() {
        autoPiP = mSharedPreferences.getBoolean(PREF_KEY_AUTO_PIP, autoPiP);
        tunneling = mSharedPreferences.getBoolean(PREF_KEY_TUNNELING, tunneling);
        skipSilence = mSharedPreferences.getBoolean(PREF_KEY_SKIP_SILENCE, skipSilence);
        frameRateMatching = mSharedPreferences.getBoolean(PREF_KEY_FRAMERATE_MATCHING, frameRateMatching);
        repeatToggle = mSharedPreferences.getBoolean(PREF_KEY_REPEAT_TOGGLE, repeatToggle);
        fileAccess = mSharedPreferences.getString(PREF_KEY_FILE_ACCESS, fileAccess);
        decoderPriority = Integer.parseInt(mSharedPreferences.getString(PREF_KEY_DECODER_PRIORITY, String.valueOf(decoderPriority)));
        mapDV7ToHevc = mSharedPreferences.getBoolean(PREF_KEY_MAP_DV7, mapDV7ToHevc);
        convertDV7ToP81 = mSharedPreferences.getBoolean(PREF_KEY_CONVERT_DV7, convertDV7ToP81);
        convertDVToHdr10Plus = mSharedPreferences.getBoolean(PREF_KEY_CONVERT_DV_HDR10PLUS, convertDVToHdr10Plus);
        dvDiagnostics = mSharedPreferences.getBoolean(PREF_KEY_DV_DIAGNOSTICS, dvDiagnostics);
        hdrBadge = mSharedPreferences.getBoolean(PREF_KEY_HDR_BADGE, hdrBadge);
        hdrBrightness = mSharedPreferences.getBoolean(PREF_KEY_HDR_BRIGHTNESS, hdrBrightness);
        languageAudio = mSharedPreferences.getString(PREF_KEY_LANGUAGE_AUDIO, languageAudio);
        subtitleStyleEmbedded = mSharedPreferences.getBoolean(PREF_KEY_SUBTITLE_STYLE_EMBEDDED, subtitleStyleEmbedded);
        subtitleStyleBold = mSharedPreferences.getBoolean(PREF_KEY_SUBTITLE_STYLE_BOLD, subtitleStyleBold);
        virtualSurround = mSharedPreferences.getBoolean(PREF_KEY_VIRTUAL_SURROUND, virtualSurround);
        try {
            virtualSurroundDialogue = Integer.parseInt(mSharedPreferences.getString(PREF_KEY_VIRTUAL_SURROUND_DIALOGUE,
                    String.valueOf(virtualSurroundDialogue)));
        } catch (NumberFormatException e) {
            virtualSurroundDialogue = DEFAULT_VIRTUAL_SURROUND_DIALOGUE;
        }
        virtualSurroundCustom = RoomParams.parse(mSharedPreferences.getString(PREF_KEY_VIRTUAL_SURROUND_CUSTOM, null),
                RoomParams.DEFAULT);
    }

    /** Room tuned from the player: becomes the custom room. */
    public void updateVirtualSurroundCustom(RoomParams room) {
        virtualSurroundCustom = room;
        mSharedPreferences.edit().putString(PREF_KEY_VIRTUAL_SURROUND_CUSTOM, room.serialize()).apply();
    }

    /** Virtual room and dialogue back to the defaults. */
    public void resetVirtualSurround() {
        virtualSurroundCustom = RoomParams.DEFAULT;
        virtualSurroundDialogue = DEFAULT_VIRTUAL_SURROUND_DIALOGUE;
        mSharedPreferences.edit()
                .remove(PREF_KEY_VIRTUAL_SURROUND_CUSTOM)
                .remove(PREF_KEY_VIRTUAL_SURROUND_DIALOGUE)
                .apply();
    }

    /**
     * Dialogue boost in use, dB: none with the profile built into the app, which is played as it
     * was measured.
     */
    public int getVirtualSurroundDialogue() {
        return getBundledProfile(mContext) != null ? 0 : virtualSurroundDialogue;
    }

    public void updateVirtualSurroundDialogue(int decibels) {
        virtualSurroundDialogue = decibels;
        mSharedPreferences.edit().putString(PREF_KEY_VIRTUAL_SURROUND_DIALOGUE, String.valueOf(decibels)).apply();
    }

    /**
     * Folder, in the assets of the app, of a profile built into the app: a HeSuVi style 14 channel
     * WAV file, whose name (without extension) is shown in the player. Optional: without it the
     * virtual surround uses the built-in virtual room. The repository holds none (see README).
     */
    static final String BUNDLED_PROFILE_DIR = "virtual_surround";

    private static HesuviResponses bundledProfile;
    private static boolean bundledProfileChecked;

    /** @return the profile built into the app, or null */
    static synchronized HesuviResponses getBundledProfile(Context context) {
        if (!bundledProfileChecked) {
            bundledProfileChecked = true;
            final AssetManager assets = context.getApplicationContext().getAssets();
            try {
                final String[] names = assets.list(BUNDLED_PROFILE_DIR);
                if (names != null) {
                    Arrays.sort(names);
                    for (String name : names) {
                        if (name.toLowerCase(Locale.ROOT).endsWith(".wav")) {
                            bundledProfile = HesuviResponses.fromAsset(assets, BUNDLED_PROFILE_DIR + "/" + name);
                            break;
                        }
                    }
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        return bundledProfile;
    }

    /** The room in use: the profile built into the app if there is one, otherwise the virtual room. */
    public RoomModel getVirtualSurroundRoomModel() {
        final HesuviResponses bundled = getBundledProfile(mContext);
        return bundled != null ? bundled : virtualSurroundCustom;
    }

    public void updateMedia(final Context context, final Uri uri, final String type) {
        mediaUri = uri;
        mediaType = type;
        updateSubtitle(null);
        updateMeta(null, null, AspectRatioFrameLayout.RESIZE_MODE_FIT, 1.f, 1.f);

        if (mediaType != null && mediaType.endsWith("/*")) {
            mediaType = null;
        }

        if (mediaType == null) {
            if (ContentResolver.SCHEME_CONTENT.equals(mediaUri.getScheme())) {
                mediaType = context.getContentResolver().getType(mediaUri);
            }
        }
        // HLS and DASH links labelled with a type the player does not know would be read as files
        mediaType = ExternalApps.normalizeMimeType(mediaType);

        if (persistentMode) {
            final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
            if (mediaUri == null)
                sharedPreferencesEditor.remove(PREF_KEY_MEDIA_URI);
            else
                sharedPreferencesEditor.putString(PREF_KEY_MEDIA_URI, mediaUri.toString());
            if (mediaType == null)
                sharedPreferencesEditor.remove(PREF_KEY_MEDIA_TYPE);
            else
                sharedPreferencesEditor.putString(PREF_KEY_MEDIA_TYPE, mediaType);
            sharedPreferencesEditor.apply();
        }
    }

    /** The type of the current media, found out while playing it (e.g. a playlist without extension). */
    public void updateMediaType(final String type) {
        mediaType = type;
        if (persistentMode) {
            mSharedPreferences.edit().putString(PREF_KEY_MEDIA_TYPE, type).apply();
        }
    }

    public void updateSubtitle(final Uri uri) {
        subtitleUri = uri;
        subtitleTrackId = null;
        if (persistentMode) {
            final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
            if (uri == null)
                sharedPreferencesEditor.remove(PREF_KEY_SUBTITLE_URI);
            else
                sharedPreferencesEditor.putString(PREF_KEY_SUBTITLE_URI, uri.toString());
            sharedPreferencesEditor.remove(PREF_KEY_SUBTITLE_TRACK_ID);
            sharedPreferencesEditor.apply();
        }
    }

    public void updatePosition(final long position) {
        if (mediaUri == null)
            return;

        while (positions.size() > 100)
            positions.remove(positions.keySet().toArray()[0]);

        if (persistentMode) {
            positions.put(mediaUri.toString(), position);
            savePositions();
        } else {
            nonPersitentPosition = position;
        }
    }

    public void updateBrightness(final int brightness) {
        if (brightness >= -1) {
            this.brightness = brightness;
            final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
            sharedPreferencesEditor.putInt(PREF_KEY_BRIGHTNESS, brightness);
            sharedPreferencesEditor.apply();
        }
    }

    public void markFirstRun() {
        this.firstRun = false;
        final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
        sharedPreferencesEditor.putBoolean(PREF_KEY_FIRST_RUN, false);
        sharedPreferencesEditor.apply();
    }

    public void markScopeAsked() {
        this.askScope = false;
        final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
        sharedPreferencesEditor.putBoolean(PREF_KEY_ASK_SCOPE, false);
        sharedPreferencesEditor.apply();
    }

    private void savePositions() {
        try {
            FileOutputStream fos = mContext.openFileOutput("positions", Context.MODE_PRIVATE);
            ObjectOutputStream os = new ObjectOutputStream(fos);
            os.writeObject(positions);
            os.close();
            fos.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void loadPositions() {
        try {
            FileInputStream fis = mContext.openFileInput("positions");
            ObjectInputStream is = new ObjectInputStream(fis);
            positions = (LinkedHashMap) is.readObject();
            is.close();
            fis.close();
        } catch (Exception e) {
            e.printStackTrace();
            positions = new LinkedHashMap(10);
        }
    }

    public long getPosition() {
        if (!persistentMode) {
            return nonPersitentPosition;
        }

        Object val = positions.get(mediaUri.toString());
        if (val != null)
            return (long) val;

        // Return position for uri from limited scope (loaded after using Next action)
        if (ContentResolver.SCHEME_CONTENT.equals(mediaUri.getScheme())) {
            final String searchPath = SubtitleUtils.getTrailPathFromUri(mediaUri);
            if (searchPath == null || searchPath.length() < 1)
                return 0L;
            final Set<String> keySet = positions.keySet();
            final Object[] keys = keySet.toArray();
            for (int i = keys.length; i > 0; i--) {
                final String key = (String) keys[i - 1];
                final Uri uri = Uri.parse(key);
                if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                    final String keyPath = SubtitleUtils.getTrailPathFromUri(uri);
                    if (searchPath.equals(keyPath)) {
                        return (long) positions.get(key);
                    }
                }
            }
        }

        return 0L;
    }

    public void updateOrientation() {
        final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
        sharedPreferencesEditor.putInt(PREF_KEY_ORIENTATION, orientation.value);
        sharedPreferencesEditor.apply();
    }

    public void updateMeta(final String audioTrackId, final String subtitleTrackId, final int resizeMode, final float scale, final float speed) {
        this.audioTrackId = audioTrackId;
        this.subtitleTrackId = subtitleTrackId;
        this.resizeMode = resizeMode;
        this.scale = scale;
        this.speed = speed;
        if (persistentMode) {
            final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
            if (audioTrackId == null)
                sharedPreferencesEditor.remove(PREF_KEY_AUDIO_TRACK_ID);
            else
                sharedPreferencesEditor.putString(PREF_KEY_AUDIO_TRACK_ID, audioTrackId);
            if (subtitleTrackId == null)
                sharedPreferencesEditor.remove(PREF_KEY_SUBTITLE_TRACK_ID);
            else
                sharedPreferencesEditor.putString(PREF_KEY_SUBTITLE_TRACK_ID, subtitleTrackId);
            sharedPreferencesEditor.putInt(PREF_KEY_RESIZE_MODE, resizeMode);
            sharedPreferencesEditor.putFloat(PREF_KEY_SCALE, scale);
            sharedPreferencesEditor.putFloat(PREF_KEY_SPEED, speed);
            sharedPreferencesEditor.apply();
        }
    }

    public void updateScope(final Uri uri) {
        scopeUri = uri;
        final SharedPreferences.Editor sharedPreferencesEditor = mSharedPreferences.edit();
        if (uri == null)
            sharedPreferencesEditor.remove(PREF_KEY_SCOPE_URI);
        else
            sharedPreferencesEditor.putString(PREF_KEY_SCOPE_URI, uri.toString());
        sharedPreferencesEditor.apply();
    }

    public void setPersistent(boolean persistentMode) {
        this.persistentMode = persistentMode;
    }
}