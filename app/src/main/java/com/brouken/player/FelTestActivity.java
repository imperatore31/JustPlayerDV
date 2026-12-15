package com.brouken.player;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AppCompatActivity;

import com.brouken.player.dovi.FelExitInfo;
import com.brouken.player.dovi.FelTestRunner;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * Screen of the experimental "FEL test" (Settings, dangerous section, Android 10+): picks a
 * profile 7 FEL video, runs {@link FelTestRunner} on a background thread and opens the results.
 */
@RequiresApi(29)
public class FelTestActivity extends AppCompatActivity {

    private static final String PREFS = "fel_test";
    private static final String KEY_SOURCE = "source";
    private static final String KEY_SOURCE_NAME = "sourceName";
    private static final String KEY_START_MINUTES = "startMinutes";
    private static final String KEY_DURATION = "durationSeconds";
    private static final String KEY_FILE_C = "fileC";
    private static final String KEY_URI_A = "uriA";
    private static final String KEY_URI_B = "uriB";
    private static final String KEY_URI_C = "uriC";
    private static final String KEY_REPORT = "report";
    private static final String KEY_SUCCESS = "success";
    /** Report so far, kept while running in case the app is closed during the test. */
    private static final String KEY_PARTIAL_REPORT = "partialReport";
    /** When the test started (System.currentTimeMillis), to find why Android closed the app. */
    private static final String KEY_STARTED_AT = "startedAt";
    /** Java error that closed the app during the test. */
    private static final String KEY_CRASH = "crash";
    private static boolean crashHandlerInstalled;

    // The test keeps running if the screen is closed: its state lives here.
    private static volatile FelTestRunner runner;
    private static volatile int progressPhase;
    private static volatile int progressPercent;
    private static volatile String progressDetail = "";
    private boolean stoppedWhileRunning;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private TextView sourceText;
    private EditText startEdit;
    private EditText durationEdit;
    private CheckBox fileCCheck;
    private Button runButton;
    private ProgressBar progressBar;
    private TextView statusText;
    private Button openA;
    private Button openB;
    private Button openC;
    private LinearLayout reportButtons;
    private TextView reportText;

    private final ActivityResultLauncher<String[]> pickVideo =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::onVideoPicked);

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateState();
            if (runner != null) {
                handler.postDelayed(this, 500);
            }
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        setContentView(buildLayout());
        updateState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    @Override
    protected void onStart() {
        super.onStart();
        final FelTestRunner current = runner;
        if (current != null && stoppedWhileRunning) {
            current.note("Note: back on the test screen (" + progressWhere() + ")");
        }
        stoppedWhileRunning = false;
    }

    private static String progressWhere() {
        return progressDetail.isEmpty() ? progressPercent + "% of the phase" : progressDetail;
    }

    @Override
    protected void onStop() {
        super.onStop();
        final FelTestRunner current = runner;
        if (current != null && !isChangingConfigurations()) {
            stoppedWhileRunning = true;
            current.note("Note: the test screen was left (screen off, Home or another app) at " + progressWhere());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Layout

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private TextView text(LinearLayout parent, CharSequence value, float sizeSp) {
        final TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setPadding(0, dp(6), 0, dp(6));
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, int text, View.OnClickListener listener) {
        final Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(listener);
        parent.addView(button, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return button;
    }

    private EditText number(LinearLayout parent, int label, String value) {
        text(parent, getString(label), 15);
        final EditText edit = new EditText(this);
        edit.setInputType(InputType.TYPE_CLASS_NUMBER);
        edit.setText(value);
        edit.setSelectAllOnFocus(true);
        parent.addView(edit);
        return edit;
    }

    private View buildLayout() {
        final ScrollView scroll = new ScrollView(this);
        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        final int padding = dp(16);
        layout.setPadding(padding, padding, padding, padding);
        scroll.addView(layout);

        final TextView title = text(layout, getString(R.string.fel_test_title), 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        text(layout, getString(R.string.fel_test_intro), 15);

        button(layout, R.string.fel_test_pick, v -> pickVideo.launch(new String[]{"video/*"}));
        sourceText = text(layout, "", 15);
        sourceText.setTypeface(Typeface.DEFAULT_BOLD);

        startEdit = number(layout, R.string.fel_test_start, String.valueOf(prefs.getInt(KEY_START_MINUTES, 10)));
        durationEdit = number(layout, R.string.fel_test_duration, String.valueOf(prefs.getInt(KEY_DURATION, 60)));
        fileCCheck = new CheckBox(this);
        fileCCheck.setText(R.string.fel_test_file_c);
        fileCCheck.setChecked(prefs.getBoolean(KEY_FILE_C, false));
        layout.addView(fileCCheck);

        runButton = button(layout, R.string.fel_test_run, v -> onRunClicked());
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        layout.addView(progressBar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        statusText = text(layout, "", 15);

        openA = button(layout, R.string.fel_test_open_a, v -> open(KEY_URI_A));
        openB = button(layout, R.string.fel_test_open_b, v -> open(KEY_URI_B));
        openC = button(layout, R.string.fel_test_open_c, v -> open(KEY_URI_C));
        text(layout, getString(R.string.fel_test_compare), 14);

        reportButtons = new LinearLayout(this);
        reportButtons.setOrientation(LinearLayout.VERTICAL);
        layout.addView(reportButtons);
        button(reportButtons, R.string.fel_test_copy, v -> copyReport());
        button(reportButtons, R.string.fel_test_share, v -> shareReport());
        reportText = text(layout, "", 11);
        reportText.setTypeface(Typeface.MONOSPACE);
        reportText.setTextIsSelectable(true);

        // Edge to edge (Android 15+): keep the content out of the system bars
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        scroll.setClipToPadding(false);
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
        }
        return scroll;
    }

    // ---------------------------------------------------------------------------------------------
    // State

    private void updateState() {
        final boolean running = runner != null;
        final String source = prefs.getString(KEY_SOURCE, null);
        sourceText.setText(source != null ? prefs.getString(KEY_SOURCE_NAME, source) : getString(R.string.fel_test_no_source));
        runButton.setText(running ? R.string.fel_test_cancel : R.string.fel_test_run);
        runButton.setEnabled(running || source != null);
        startEdit.setEnabled(!running);
        durationEdit.setEnabled(!running);
        fileCCheck.setEnabled(!running);
        progressBar.setVisibility(running ? View.VISIBLE : View.GONE);
        if (running) {
            final FelTestRunner current = runner;
            progressBar.setProgress(progressPercent);
            final String detail = progressDetail;
            statusText.setText(getString(phaseText(progressPhase)) + (detail.isEmpty() ? "" : "\n" + detail));
            if (current != null) {
                reportText.setText(current.getReport());
            }
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            String report = prefs.getString(KEY_REPORT, null);
            if (report == null && prefs.getString(KEY_PARTIAL_REPORT, null) != null) {
                report = interruptedReport();
                // Once: Android's record of the closing is read only here
                prefs.edit().putString(KEY_REPORT, report).putBoolean(KEY_SUCCESS, false)
                        .remove(KEY_PARTIAL_REPORT).remove(KEY_CRASH).apply();
            }
            statusText.setText(report == null ? "" : getString(prefs.getBoolean(KEY_SUCCESS, false)
                    ? R.string.fel_test_done : R.string.fel_test_failed));
            reportText.setText(report == null ? "" : report);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        openA.setVisibility(!running && prefs.getString(KEY_URI_A, null) != null ? View.VISIBLE : View.GONE);
        openB.setVisibility(!running && prefs.getString(KEY_URI_B, null) != null ? View.VISIBLE : View.GONE);
        openC.setVisibility(!running && prefs.getString(KEY_URI_C, null) != null ? View.VISIBLE : View.GONE);
        reportButtons.setVisibility(reportText.getText().length() > 0 ? View.VISIBLE : View.GONE);
    }

    /** The report saved while running, with why the app was closed (Java error or Android's record). */
    private String interruptedReport() {
        final String partial = prefs.getString(KEY_PARTIAL_REPORT, "");
        final StringBuilder sb = new StringBuilder(partial);
        sb.append("\nINTERRUPTED: the app was closed during the test (it stopped after the last line above).\n");
        final String crash = prefs.getString(KEY_CRASH, null);
        if (crash != null) {
            sb.append(crash).append('\n');
        }
        long startedAt = prefs.getLong(KEY_STARTED_AT, 0);
        if (startedAt == 0) {
            // Test started by an older version: the time on the first line of the report
            startedAt = reportStartTime(partial);
        }
        final String exit = startedAt > 0 ? FelExitInfo.describeExitSince(this, startedAt) : null;
        if (exit != null) {
            sb.append(exit).append('\n');
        } else if (crash == null && startedAt > 0) {
            sb.append(Build.VERSION.SDK_INT >= 30 ? "Android recorded no reason.\n"
                    : "The reason can't be read on this Android version.\n");
        }
        return sb.toString();
    }

    /** The start of the test from the first line of its report ("... FEL test - 2026-12-15 16:00"), or 0. */
    private static long reportStartTime(String report) {
        final java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("FEL test - (\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2})").matcher(report);
        if (!matcher.find()) {
            return 0;
        }
        try {
            final java.util.Date date = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                    .parse(matcher.group(1));
            return date != null ? date.getTime() : 0;
        } catch (java.text.ParseException e) {
            return 0;
        }
    }

    /** Keeps the stack trace of a Java error that closes the app during the test (then Android shows it as usual). */
    private static void installCrashHandler(Context appContext) {
        if (crashHandlerInstalled) {
            return;
        }
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            if (runner != null) {
                try {
                    final StringWriter trace = new StringWriter();
                    error.printStackTrace(new PrintWriter(trace));
                    final String[] lines = trace.toString().split("\n");
                    final StringBuilder sb = new StringBuilder("Java error in thread \"" + thread.getName() + "\":");
                    for (int i = 0; i < lines.length && i < 25; i++) {
                        sb.append("\n  ").append(lines[i].trim());
                    }
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putString(KEY_CRASH, sb.toString()).commit();
                } catch (Throwable ignored) {
                    // Keep the default behaviour
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    private static int phaseText(int phase) {
        switch (phase) {
            case FelTestRunner.PHASE_FILE_A:
                return R.string.fel_test_phase_a;
            case FelTestRunner.PHASE_FILE_B:
                return R.string.fel_test_phase_b;
            case FelTestRunner.PHASE_FILE_C:
                return R.string.fel_test_phase_c;
            default:
                return R.string.fel_test_phase_read;
        }
    }

    private void onVideoPicked(@Nullable Uri uri) {
        if (uri == null) {
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException e) {
            // Readable for this session only
        }
        String name = uri.getLastPathSegment();
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                name = cursor.getString(0);
            }
        } catch (RuntimeException e) {
            // Keep the path segment
        }
        prefs.edit().putString(KEY_SOURCE, uri.toString()).putString(KEY_SOURCE_NAME, name).apply();
        updateState();
    }

    private static int parse(EditText edit, int fallback, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(edit.getText().toString().trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void onRunClicked() {
        final FelTestRunner current = runner;
        if (current != null) {
            current.cancel();
            return;
        }
        final String source = prefs.getString(KEY_SOURCE, null);
        if (source == null) {
            return;
        }
        final int startMinutes = parse(startEdit, 10, 0, 600);
        final int durationSeconds = parse(durationEdit, 60, 10, 180);
        startEdit.setText(String.valueOf(startMinutes));
        durationEdit.setText(String.valueOf(durationSeconds));
        prefs.edit()
                .putInt(KEY_START_MINUTES, startMinutes)
                .putInt(KEY_DURATION, durationSeconds)
                .putBoolean(KEY_FILE_C, fileCCheck.isChecked())
                .remove(KEY_URI_A).remove(KEY_URI_B).remove(KEY_URI_C).remove(KEY_REPORT).remove(KEY_SUCCESS)
                .remove(KEY_PARTIAL_REPORT).remove(KEY_CRASH)
                .putLong(KEY_STARTED_AT, System.currentTimeMillis())
                .commit();

        final FelTestRunner.Options options = new FelTestRunner.Options();
        options.source = Uri.parse(source);
        options.sourceName = prefs.getString(KEY_SOURCE_NAME, "video");
        options.startUs = startMinutes * 60_000_000L;
        options.durationUs = durationSeconds * 1_000_000L;
        options.withoutResidualFile = fileCCheck.isChecked();

        progressPhase = FelTestRunner.PHASE_READING;
        progressPercent = 0;
        progressDetail = "";
        final Context appContext = getApplicationContext();
        final FelTestRunner newRunner = new FelTestRunner(appContext, options, (phase, percent, detail) -> {
            progressPhase = phase;
            progressPercent = percent;
            progressDetail = detail;
        });
        // The runner keeps its report here after each line, also when this screen is not shown
        newRunner.setReportListener(report -> appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PARTIAL_REPORT, report).commit());
        installCrashHandler(appContext);
        runner = newRunner;
        final Thread thread = new Thread(() -> {
            final FelTestRunner.Result result = newRunner.run();
            final SharedPreferences.Editor editor = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
            editor.putString(KEY_REPORT, result.report).putBoolean(KEY_SUCCESS, result.success).remove(KEY_PARTIAL_REPORT);
            if (result.fileA != null) {
                editor.putString(KEY_URI_A, result.fileA.toString());
            }
            if (result.fileB != null) {
                editor.putString(KEY_URI_B, result.fileB.toString());
            }
            if (result.fileC != null) {
                editor.putString(KEY_URI_C, result.fileC.toString());
            }
            editor.commit();
            runner = null;
        }, "FelTest");
        thread.start();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    private void open(String key) {
        final String uri = prefs.getString(key, null);
        if (uri == null) {
            return;
        }
        final Intent intent = new Intent(this, PlayerActivity.class);
        intent.setAction(Intent.ACTION_VIEW);
        intent.setDataAndType(Uri.parse(uri), "video/x-matroska");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(intent);
    }

    private String currentReport() {
        return reportText.getText().toString();
    }

    private void copyReport() {
        final ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.fel_test_title), currentReport()));
            Toast.makeText(this, R.string.fel_test_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareReport() {
        final Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.fel_test_title));
        intent.putExtra(Intent.EXTRA_TEXT, currentReport());
        startActivity(Intent.createChooser(intent, getString(R.string.fel_test_share)));
    }
}
