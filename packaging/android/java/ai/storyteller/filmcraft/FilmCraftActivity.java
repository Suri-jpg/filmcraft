package ai.storyteller.filmcraft;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Process;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class FilmCraftActivity extends NativeActivity {
    static {
        System.loadLibrary("filmcraft_android");
    }

    private static final int REQ_OPEN_BASE = 0x10000;
    private static final int REQ_SAVE_BASE = 0x20000;
    private static final int REQ_FOLDER_BASE = 0x30000;
    private static final int REQ_MASK = 0xFFFF;
    private static final String IME_SENTINEL = "\u200B\u200B";
    private static final String PREFS_SAF_SAVES = "saf_save_targets";

    private final ConcurrentHashMap<Integer, Long> pendingTickets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> pendingSaveNames = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Uri> safSaveTargets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> safSaveStamps = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService syncScheduler = Executors.newSingleThreadScheduledExecutor();
    private int nextReq = 1;
    private EditText imeBridge;
    private boolean resettingImeText = false;
    private boolean imeVisible = false;

    @SuppressWarnings("deprecation")
    private FileObserver safSaveObserver;

    private final Object audioLock = new Object();
    private volatile boolean audioRunning = false;
    private Thread audioThread;
    private AudioTrack audioTrack;

    private static native void nativeRegisterActivity(Activity activity);
    private static native void nativeOnPointerBatch(int action, int pointerId, int toolType, int buttons, float[] samples);
    private static native void nativeOnTextCommit(String text);
    private static native void nativeOnKeyEvent(int keyCode, boolean pressed, int metaState);
    private static native void nativeOnSafOpened(long ticket, String[] localPaths);
    private static native void nativeOnSafSaved(long ticket, String localPath);
    private static native void nativeOnSafCancelled(long ticket);
    private static native void nativeAudioFill(float[] buffer, long playbackHeadFrames);
    private static native void nativeOnSafeAreaInsets(int left, int top, int right, int bottom);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().takeInputQueue(null);
        nativeRegisterActivity(this);
        installImeBridge();
        applyTabletImmersiveMode();
        initSafSaveSync();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyTabletImmersiveMode();
        }
    }

    @Override
    protected void onPause() {
        stopAudioOut();
        flushSafSavesAsync();
        super.onPause();
    }

    @Override
    protected void onStop() {
        flushSafSavesAsync();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopAudioOut();
        if (safSaveObserver != null) {
            safSaveObserver.stopWatching();
            safSaveObserver = null;
        }
        syncScheduler.shutdownNow();
        ioExecutor.shutdown();
        super.onDestroy();
    }

    private void applyTabletImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            );
        }
        getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets ins = insets.getInsets(WindowInsets.Type.displayCutout());
                nativeOnSafeAreaInsets(ins.left, ins.top, ins.right, ins.bottom);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && insets.getDisplayCutout() != null) {
                android.view.DisplayCutout dc = insets.getDisplayCutout();
                nativeOnSafeAreaInsets(dc.getSafeInsetLeft(), dc.getSafeInsetTop(), dc.getSafeInsetRight(), dc.getSafeInsetBottom());
            } else {
                nativeOnSafeAreaInsets(0, 0, 0, 0);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    private void installImeBridge() {
        imeBridge = new EditText(this);
        imeBridge.setAlpha(0.01f);
        imeBridge.setBackground(null);
        imeBridge.setFocusable(false);
        imeBridge.setFocusableInTouchMode(false);
        imeBridge.setVisibility(View.GONE);
        imeBridge.setInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE
        );
        imeBridge.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        imeBridge.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (resettingImeText || BaseInputConnection.getComposingSpanStart(s) != -1) {
                    return;
                }
                String current = s.toString();
                if (!current.startsWith(IME_SENTINEL)) {
                    int kept = current.startsWith("\u200B") ? 1 : 0;
                    int deleted = IME_SENTINEL.length() - kept;
                    for (int i = 0; i < deleted; i++) {
                        nativeOnKeyEvent(KeyEvent.KEYCODE_DEL, true, 0);
                        nativeOnKeyEvent(KeyEvent.KEYCODE_DEL, false, 0);
                    }
                    String rest = current.substring(kept).replace("\u200B", "");
                    resetImeSentinel(s);
                    if (!rest.isEmpty()) {
                        commitTextWithNewlines(rest);
                    }
                } else if (current.length() > IME_SENTINEL.length()) {
                    String added = current.substring(IME_SENTINEL.length()).replace("\u200B", "");
                    resetImeSentinel(s);
                    if (!added.isEmpty()) {
                        commitTextWithNewlines(added);
                    }
                }
            }
        });
        addContentView(imeBridge, new ViewGroup.LayoutParams(2, 2));
    }

    private void resetImeSentinel(Editable s) {
        resettingImeText = true;
        s.replace(0, s.length(), IME_SENTINEL);
        if (imeBridge != null) {
            imeBridge.setSelection(IME_SENTINEL.length());
        }
        resettingImeText = false;
    }

    private void commitTextWithNewlines(String text) {
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                if (i > start) {
                    nativeOnTextCommit(text.substring(start, i));
                }
                nativeOnKeyEvent(KeyEvent.KEYCODE_ENTER, true, 0);
                nativeOnKeyEvent(KeyEvent.KEYCODE_ENTER, false, 0);
                start = i + 1;
            }
        }
        if (start < text.length()) {
            nativeOnTextCommit(text.substring(start));
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        forwardMotionEvent(event);
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        forwardMotionEvent(event);
        return true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int action = event.getAction();
        int keyCode = event.getKeyCode();
        if (action == KeyEvent.ACTION_MULTIPLE && event.getCharacters() != null) {
            commitTextWithNewlines(event.getCharacters());
            return true;
        }
        boolean textProducedByIme = event.getUnicodeChar() >= 32
                && keyCode != KeyEvent.KEYCODE_ENTER
                && keyCode != KeyEvent.KEYCODE_DEL
                && keyCode != KeyEvent.KEYCODE_FORWARD_DEL
                && keyCode != KeyEvent.KEYCODE_TAB
                && keyCode != KeyEvent.KEYCODE_DPAD_LEFT
                && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT
                && keyCode != KeyEvent.KEYCODE_DPAD_UP
                && keyCode != KeyEvent.KEYCODE_DPAD_DOWN;
        boolean hasMods = event.isCtrlPressed() || event.isAltPressed() || event.isMetaPressed();
        if (action == KeyEvent.ACTION_DOWN) {
            if (!textProducedByIme || hasMods) {
                nativeOnKeyEvent(keyCode, true, event.getMetaState());
            } else if (!imeVisible) {
                nativeOnTextCommit(new String(Character.toChars(event.getUnicodeChar())));
            }
        } else if (action == KeyEvent.ACTION_UP) {
            if (!textProducedByIme || hasMods) {
                nativeOnKeyEvent(keyCode, false, event.getMetaState());
            }
        }
        return keyCode == KeyEvent.KEYCODE_BACK ? super.dispatchKeyEvent(event) : true;
    }

    private void forwardMotionEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int buttons = event.getButtonState();
        int historySize = event.getHistorySize();

        if (action == MotionEvent.ACTION_DOWN
                || action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_POINTER_UP) {
            sendPointerSamples(action, event, event.getActionIndex(), buttons, 0);
            return;
        }

        int count = event.getPointerCount();
        for (int idx = 0; idx < count; idx++) {
            sendPointerSamples(action, event, idx, buttons, historySize);
        }
    }

    private void sendPointerSamples(int action, MotionEvent event, int idx, int buttons, int historySize) {
        int total = historySize + 1;
        float[] packed = new float[total * 5];
        int offset = 0;
        for (int h = 0; h < historySize; h++) {
            packed[offset++] = event.getHistoricalX(idx, h);
            packed[offset++] = event.getHistoricalY(idx, h);
            packed[offset++] = event.getHistoricalPressure(idx, h);
            packed[offset++] = event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, idx, h);
            packed[offset++] = event.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, idx, h);
        }
        packed[offset++] = event.getX(idx);
        packed[offset++] = event.getY(idx);
        packed[offset++] = event.getPressure(idx);
        packed[offset++] = event.getAxisValue(MotionEvent.AXIS_TILT, idx);
        packed[offset] = event.getAxisValue(MotionEvent.AXIS_ORIENTATION, idx);

        nativeOnPointerBatch(action, event.getPointerId(idx), event.getToolType(idx), buttons, packed);
    }

    public String getAppFilesDir() {
        File dir = getFilesDir();
        return dir != null ? dir.getAbsolutePath() : null;
    }

    public void setSoftKeyboardVisible(boolean visible) {
        runOnUiThread(() -> {
            imeVisible = visible;
            if (imeBridge == null) {
                return;
            }
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) {
                return;
            }
            if (visible) {
                resettingImeText = true;
                imeBridge.setText(IME_SENTINEL);
                imeBridge.setSelection(IME_SENTINEL.length());
                resettingImeText = false;
                imeBridge.setVisibility(View.VISIBLE);
                imeBridge.setFocusable(true);
                imeBridge.setFocusableInTouchMode(true);
                imeBridge.requestFocus();
                imeBridge.post(() -> imm.showSoftInput(imeBridge, InputMethodManager.SHOW_IMPLICIT));
            } else {
                imm.hideSoftInputFromWindow(imeBridge.getWindowToken(), 0);
                imeBridge.clearFocus();
                imeBridge.setFocusable(false);
                imeBridge.setFocusableInTouchMode(false);
                imeBridge.setVisibility(View.GONE);
            }
        });
    }

    public void startAudioOut(int sampleRate, int channels) {
        synchronized (audioLock) {
            stopAudioOut();
            int chMask = channels <= 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minBytes = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_FLOAT);
            int bufBytes = Math.max(minBytes, 4096 * channels * 4);
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(chMask)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            audioTrack = track;
            audioRunning = true;
            track.play();
            final int chunkFloats = 1024 * channels;
            audioThread = new Thread(() -> {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                float[] buf = new float[chunkFloats];
                while (audioRunning) {
                    long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    nativeAudioFill(buf, head);
                    if (!audioRunning) {
                        break;
                    }
                    track.write(buf, 0, buf.length, AudioTrack.WRITE_BLOCKING);
                }
            }, "FilmCraftAudio");
            audioThread.start();
        }
    }

    public void stopAudioOut() {
        synchronized (audioLock) {
            audioRunning = false;
            if (audioTrack != null) {
                try {
                    audioTrack.pause();
                } catch (Throwable ignored) {
                }
                try {
                    audioTrack.flush();
                } catch (Throwable ignored) {
                }
            }
            if (audioThread != null) {
                try {
                    audioThread.join(250);
                } catch (InterruptedException ignored) {
                }
                audioThread = null;
            }
            if (audioTrack != null) {
                try {
                    audioTrack.stop();
                } catch (Throwable ignored) {
                }
                try {
                    audioTrack.release();
                } catch (Throwable ignored) {
                }
                audioTrack = null;
            }
        }
    }

    public String getClipboardText() {
        final String[] holder = new String[1];
        final Object latch = new Object();
        synchronized (latch) {
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip()) {
                        ClipData clip = cm.getPrimaryClip();
                        if (clip != null && clip.getItemCount() > 0) {
                            CharSequence text = clip.getItemAt(0).coerceToText(this);
                            if (text != null) {
                                holder[0] = text.toString();
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                synchronized (latch) {
                    latch.notifyAll();
                }
            });
            try {
                latch.wait(500);
            } catch (InterruptedException ignored) {
            }
        }
        return holder[0];
    }

    public void openExternalUrl(String url) {
        runOnUiThread(() -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void initSafSaveSync() {
        SharedPreferences prefs = getSharedPreferences(PREFS_SAF_SAVES, MODE_PRIVATE);
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getValue() instanceof String) {
                try {
                    safSaveTargets.put(entry.getKey(), Uri.parse((String) entry.getValue()));
                } catch (Throwable ignored) {
                }
            }
        }
        File dir = safSaveDir();
        safSaveObserver = new FileObserver(dir.getAbsolutePath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String path) {
                if (path != null) {
                    String full = new File(dir, path).getAbsolutePath();
                    ioExecutor.execute(() -> syncOneSafTarget(full));
                }
            }
        };
        safSaveObserver.startWatching();
        syncScheduler.scheduleWithFixedDelay(this::syncAllSafTargets, 700, 700, TimeUnit.MILLISECONDS);
    }

    private void flushSafSavesAsync() {
        if (!ioExecutor.isShutdown()) {
            ioExecutor.execute(this::syncAllSafTargets);
        }
    }

    private void syncAllSafTargets() {
        for (String localPath : safSaveTargets.keySet()) {
            syncOneSafTarget(localPath);
        }
    }

    private void syncOneSafTarget(String localPath) {
        Uri uri = safSaveTargets.get(localPath);
        if (uri == null) {
            return;
        }
        File file = new File(localPath);
        if (!file.exists() || file.length() <= 0) {
            return;
        }
        long stamp = (file.lastModified() << 20) ^ file.length();
        Long prev = safSaveStamps.get(localPath);
        if (prev != null && prev == stamp) {
            return;
        }
        try (InputStream in = new FileInputStream(file);
             OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) {
                return;
            }
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            safSaveStamps.put(localPath, stamp);
        } catch (Throwable ignored) {
        }
    }

    public void openSafPicker(long ticket, boolean multiple, String mimeList) {
        runOnUiThread(() -> {
            int reqCode = REQ_OPEN_BASE | ((nextReq++) & REQ_MASK);
            pendingTickets.put(reqCode, ticket);

            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
            if (mimeList != null && !mimeList.isEmpty()) {
                String[] mimes = mimeList.split(",");
                if (mimes.length > 0) {
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
                }
            }
            startActivityForResult(intent, reqCode);
        });
    }

    public void saveSafPicker(long ticket, String fileName, String mimeType) {
        runOnUiThread(() -> {
            int reqCode = REQ_SAVE_BASE | ((nextReq++) & REQ_MASK);
            pendingTickets.put(reqCode, ticket);
            String safeName = (fileName == null || fileName.isEmpty()) ? "Untitled.fcproj" : fileName;
            pendingSaveNames.put(reqCode, safeName);

            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType((mimeType == null || mimeType.isEmpty()) ? "application/octet-stream" : mimeType);
            intent.putExtra(Intent.EXTRA_TITLE, safeName);
            startActivityForResult(intent, reqCode);
        });
    }

    public void openSafFolderPicker(long ticket) {
        runOnUiThread(() -> {
            int reqCode = REQ_FOLDER_BASE | ((nextReq++) & REQ_MASK);
            pendingTickets.put(reqCode, ticket);
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            startActivityForResult(intent, reqCode);
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Long ticket = pendingTickets.remove(requestCode);
        String saveName = pendingSaveNames.remove(requestCode);
        if (ticket == null) {
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            nativeOnSafCancelled(ticket);
            return;
        }

        int kind = requestCode & ~REQ_MASK;
        if (kind == REQ_FOLDER_BASE) {
            Uri treeUri = data.getData();
            if (treeUri != null) {
                takePersistablePermissions(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            }
            File dir = new File(getFilesDir(), "exports");
            dir.mkdirs();
            nativeOnSafOpened(ticket, new String[]{dir.getAbsolutePath()});
            return;
        }

        if (kind == REQ_SAVE_BASE) {
            Uri uri = data.getData();
            if (uri == null) {
                nativeOnSafCancelled(ticket);
                return;
            }
            takePersistablePermissions(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            String name = queryDisplayName(uri, saveName != null ? saveName : "Untitled.fcproj");
            File localFile = new File(safSaveDir(), ticket + "_" + sanitizeName(name));
            String localPath = localFile.getAbsolutePath();
            safSaveTargets.put(localPath, uri);
            getSharedPreferences(PREFS_SAF_SAVES, MODE_PRIVATE).edit().putString(localPath, uri.toString()).apply();
            nativeOnSafSaved(ticket, localPath);
            return;
        }

        List<Uri> uris = extractUris(data);
        if (uris.isEmpty()) {
            nativeOnSafCancelled(ticket);
            return;
        }
        ioExecutor.execute(() -> {
            List<String> localPaths = new ArrayList<>();
            for (Uri uri : uris) {
                takePersistablePermissions(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                File mirrored = copyUriToMirror(ticket, uri);
                if (mirrored != null) {
                    localPaths.add(mirrored.getAbsolutePath());
                }
            }
            nativeOnSafOpened(ticket, localPaths.toArray(new String[0]));
        });
    }

    private void takePersistablePermissions(Uri uri, int flags) {
        try {
            getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Throwable ignored) {
        }
    }

    private List<Uri> extractUris(Intent data) {
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) {
                    uris.add(u);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        return uris;
    }

    private File safMirrorDir() {
        File dir = new File(getFilesDir(), "saf_imports");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private File safSaveDir() {
        File dir = new File(getFilesDir(), "saf_saves");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private File copyUriToMirror(long ticket, Uri uri) {
        String name = queryDisplayName(uri, "media");
        File outFile = new File(safMirrorDir(), ticket + "_" + sanitizeName(name));
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(outFile)) {
            if (in == null) {
                return null;
            }
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return outFile;
        } catch (Exception e) {
            return null;
        }
    }

    private String queryDisplayName(Uri uri, String fallback) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0) {
                    String name = c.getString(col);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private static String sanitizeName(String name) {
        return name.replace('/', '_').replace('\\', '_');
    }
}
