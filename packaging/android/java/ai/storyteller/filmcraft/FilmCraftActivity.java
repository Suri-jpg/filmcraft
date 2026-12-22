package ai.storyteller.filmcraft;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.EditText;
import android.widget.Toast;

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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
    private static final String PREFS_SAF_TREES = "fc_saf_tree_targets";
    private static final int REQ_SHARED_FONTS = 0x4F01;
    private static final String PREFS_SHARED_FONTS = "craft_shared_fonts";

    private final ConcurrentHashMap<Integer, Long> pendingTickets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> pendingSaveNames = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Uri> safSaveTargets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Uri> safTreeTargets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> safSaveStamps = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService syncScheduler = Executors.newSingleThreadScheduledExecutor();
    private int nextReq = 1;
    private EditText imeBridge;
    private boolean resettingImeText = false;
    private boolean imeVisible = false;
    private long lastBackPressMs = 0L;
    private CraftLinkClient craftLink;
    private boolean lastHardwareKeyboard = false;
    private volatile String cachedClipboardText = null;
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;

    @SuppressWarnings("deprecation")
    private FileObserver safSaveObserver;
    @SuppressWarnings("deprecation")
    private FileObserver safImportObserver;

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
    private static native void nativeOnHardwareKeyboardChanged(boolean connected);
    private static native void nativeOnIncomingFiles(String[] paths);
    private static native void nativeOnAppPause();
    private static native void nativeOnFontsSynced(String[] newPaths);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        initSharedFontsEnv();
        super.onCreate(savedInstanceState);
        getWindow().takeInputQueue(null);
        nativeRegisterActivity(this);
        initClipboardCache();
        installImeBridge();
        applyTabletImmersiveMode();
        initSafSaveSync();
        updateHardwareKeyboardState(getResources().getConfiguration(), true);
        handleIncomingIntent(getIntent());
        craftLink = new CraftLinkClient(this, new CraftLinkClient.FileCallback() {
            @Override
            public void onFilesReceived(String[] paths) {
                nativeOnIncomingFiles(paths);
            }

            @Override
            public void onFontsSynced(String[] newPaths) {
                nativeOnFontsSynced(newPaths);
            }
        });
        craftLink.onCreate(getIntent());
        cleanupOldSafMirrors();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (craftLink != null && craftLink.handleIntent(intent)) {
            return;
        }
        handleIncomingIntent(intent);
    }

    @SuppressWarnings("deprecation")
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        final List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            uris.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) {
                uris.add(u);
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) {
                uris.addAll(list);
            }
        }
        if (uris.isEmpty()) {
            return;
        }
        ioExecutor.execute(() -> {
            List<String> mirrored = new ArrayList<>();
            long ticket = System.currentTimeMillis() & 0xFFFFFL;
            for (Uri u : uris) {
                try {
                    File f = copyUriToMirror(ticket++, u);
                    if (f != null) {
                        mirrored.add(f.getAbsolutePath());
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!mirrored.isEmpty()) {
                nativeOnIncomingFiles(mirrored.toArray(new String[0]));
            }
        });
    }

    public void performHaptic(final int kind) {
        runOnUiThread(() -> {
            View decor = getWindow().getDecorView();
            if (decor == null) {
                return;
            }
            int code = kind == 2
                    ? HapticFeedbackConstants.LONG_PRESS
                    : (kind == 1 ? HapticFeedbackConstants.KEYBOARD_TAP : HapticFeedbackConstants.CLOCK_TICK);
            decor.performHapticFeedback(code, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        });
    }

    public void setKeepScreenOn(final boolean keepOn) {
        runOnUiThread(() -> {
            if (keepOn) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateHardwareKeyboardState(getResources().getConfiguration(), false);
        syncSharedFontsAsync(false);
        if (craftLink != null) {
            craftLink.onResume();
        }
    }

    private File sharedFontsDir() {
        File dir = new File(getFilesDir(), ".local/share/fonts");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private void initSharedFontsEnv() {
        try {
            File home = getFilesDir();
            File xdg = new File(home, ".local/share");
            sharedFontsDir();
            Os.setenv("HOME", home.getAbsolutePath(), true);
            Os.setenv("XDG_DATA_HOME", xdg.getAbsolutePath(), true);
        } catch (Throwable ignored) {
        }
        syncSharedFontsAsync(false);
    }

    public void openSharedFontsPicker() {
        runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try {
                startActivityForResult(intent, REQ_SHARED_FONTS);
            } catch (Throwable ignored) {
            }
        });
    }

    private void syncSharedFontsAsync(final boolean notifyUser) {
        String saved = getSharedPreferences(PREFS_SHARED_FONTS, MODE_PRIVATE).getString("tree_uri", null);
        if (saved == null || saved.isEmpty()) {
            return;
        }
        final Uri treeUri = Uri.parse(saved);
        ioExecutor.execute(() -> {
            List<String> syncedPaths = new ArrayList<>();
            int count = mirrorSharedFontsTree(treeUri, sharedFontsDir(), syncedPaths);
            if (!syncedPaths.isEmpty() || notifyUser) {
                nativeOnFontsSynced(syncedPaths.toArray(new String[0]));
            }
            if (notifyUser) {
                runOnUiThread(() -> Toast.makeText(
                        this,
                        "Pasta de fontes vinculada: " + count + " fonte(s) sincronizada(s)",
                        Toast.LENGTH_LONG
                ).show());
            }
        });
    }

    private int mirrorSharedFontsTree(Uri treeUri, File targetDir, List<String> addedPaths) {
        int copied = 0;
        try {
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            copied = mirrorFontDocChildren(treeUri, rootDocId, targetDir, 0, addedPaths);
        } catch (Throwable ignored) {
        }
        return copied;
    }

    private static boolean isSupportedFontName(String lower) {
        return lower.endsWith(".ttf") || lower.endsWith(".otf") || lower.endsWith(".ttc")
                || lower.endsWith(".otc") || lower.endsWith(".woff") || lower.endsWith(".woff2");
    }

    private int extractFontsFromZip(Uri zipUri, File targetDir, List<String> addedPaths) {
        int count = 0;
        try (InputStream raw = getContentResolver().openInputStream(zipUri);
             ZipInputStream zis = raw != null ? new ZipInputStream(raw) : null) {
            if (zis == null) {
                return 0;
            }
            ZipEntry entry;
            byte[] buf = new byte[16384];
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName();
                if (entryName == null || entryName.contains("__MACOSX/")) {
                    continue;
                }
                int slash = Math.max(entryName.lastIndexOf('/'), entryName.lastIndexOf('\\'));
                String baseName = slash >= 0 ? entryName.substring(slash + 1) : entryName;
                if (baseName.startsWith("._") || !isSupportedFontName(baseName.toLowerCase())) {
                    continue;
                }
                File out = new File(targetDir, baseName.replaceAll("[^a-zA-Z0-9._-]", "_"));
                long sz = entry.getSize();
                if (out.exists() && sz > 0 && out.length() == sz) {
                    count++;
                    continue;
                }
                try (OutputStream os = new FileOutputStream(out)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        os.write(buf, 0, n);
                    }
                    addedPaths.add(out.getAbsolutePath());
                    count++;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return count;
    }

    private int mirrorFontDocChildren(Uri treeUri, String parentDocId, File targetDir, int depth, List<String> addedPaths) {
        if (depth > 4) {
            return 0;
        }
        int count = 0;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] proj = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
        };
        try (Cursor c = getContentResolver().query(childrenUri, proj, null, null, null)) {
            if (c == null) {
                return 0;
            }
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? -1L : c.getLong(3);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    count += mirrorFontDocChildren(treeUri, docId, targetDir, depth + 1, addedPaths);
                    continue;
                }
                String lower = name.toLowerCase();
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                if (lower.endsWith(".zip")) {
                    count += extractFontsFromZip(docUri, targetDir, addedPaths);
                    continue;
                }
                if (!isSupportedFontName(lower)) {
                    continue;
                }
                File out = new File(targetDir, name.replaceAll("[^a-zA-Z0-9._-]", "_"));
                if (out.exists() && size > 0 && out.length() == size) {
                    count++;
                    continue;
                }
                try (InputStream in = getContentResolver().openInputStream(docUri);
                     OutputStream os = new FileOutputStream(out)) {
                    if (in != null) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                        }
                        addedPaths.add(out.getAbsolutePath());
                        count++;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return count;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateHardwareKeyboardState(newConfig, false);
    }

    private void updateHardwareKeyboardState(Configuration cfg, boolean forceNotify) {
        boolean connected = cfg != null
                && cfg.keyboard != Configuration.KEYBOARD_NOKEYS
                && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
        if (!connected) {
            for (int devId : InputDevice.getDeviceIds()) {
                InputDevice dev = InputDevice.getDevice(devId);
                if (dev != null
                        && !dev.isVirtual()
                        && dev.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                    connected = true;
                    break;
                }
            }
        }
        if (forceNotify || connected != lastHardwareKeyboard) {
            lastHardwareKeyboard = connected;
            nativeOnHardwareKeyboardChanged(connected);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyTabletImmersiveMode();
            refreshClipboardCacheOnUiThread();
            updateHardwareKeyboardState(getResources().getConfiguration(), false);
        }
    }

    @Override
    protected void onPause() {
        if (craftLink != null) {
            craftLink.onPause();
        }
        nativeOnAppPause();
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
        if (safImportObserver != null) {
            safImportObserver.stopWatching();
            safImportObserver = null;
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && clipListener != null) {
                cm.removePrimaryClipChangedListener(clipListener);
            }
        } catch (Throwable ignored) {
        }
        syncAllSafTargets(true);
        syncScheduler.shutdownNow();
        ioExecutor.shutdown();
        if (craftLink != null) {
            craftLink.onDestroy();
        }
        super.onDestroy();
    }

    private void initClipboardCache() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                clipListener = this::refreshClipboardCacheOnUiThread;
                cm.addPrimaryClipChangedListener(clipListener);
            }
        } catch (Throwable ignored) {
        }
        refreshClipboardCacheOnUiThread();
    }

    private void refreshClipboardCacheOnUiThread() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                cachedClipboardText = null;
                return;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                cachedClipboardText = null;
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(this);
            cachedClipboardText = text != null ? text.toString() : null;
        } catch (Throwable ignored) {
        }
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
        addContentView(imeBridge, new ViewGroup.LayoutParams(8, 8));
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
        if (action == KeyEvent.ACTION_DOWN && event.getDeviceId() != KeyCharacterMap.VIRTUAL_KEYBOARD) {
            InputDevice dev = event.getDevice();
            if (dev != null
                    && !dev.isVirtual()
                    && dev.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                    && !lastHardwareKeyboard) {
                lastHardwareKeyboard = true;
                nativeOnHardwareKeyboardChanged(true);
            }
        }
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
        if ((keyCode == KeyEvent.KEYCODE_STYLUS_BUTTON_PRIMARY || keyCode == KeyEvent.KEYCODE_STYLUS_BUTTON_SECONDARY)
                && action == KeyEvent.ACTION_DOWN) {
            float[] packed = new float[]{getWindow().getDecorView().getWidth() * 0.5f, getWindow().getDecorView().getHeight() * 0.5f, 0f, 0f, 0f};
            nativeOnPointerBatch(11, 0, MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.BUTTON_STYLUS_PRIMARY, packed);
            return true;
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
                imeBridge.post(() -> {
                    imeBridge.requestFocus();
                    if (Build.VERSION.SDK_INT >= 30) {
                        WindowInsetsController wic = getWindow().getInsetsController();
                        if (wic != null) {
                            wic.show(WindowInsets.Type.ime());
                        }
                    }
                    imm.showSoftInput(imeBridge, InputMethodManager.SHOW_IMPLICIT);
                });
                imeBridge.postDelayed(() -> {
                    if (imeVisible && imeBridge != null && imeBridge.getVisibility() == View.VISIBLE) {
                        imeBridge.requestFocus();
                        if (Build.VERSION.SDK_INT >= 30) {
                            WindowInsetsController wic = getWindow().getInsetsController();
                            if (wic != null) {
                                wic.show(WindowInsets.Type.ime());
                            }
                        }
                        @SuppressWarnings("deprecation")
                        int forced = InputMethodManager.SHOW_FORCED;
                        imm.showSoftInput(imeBridge, forced);
                    }
                }, 90L);
            } else {
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController wic = getWindow().getInsetsController();
                    if (wic != null) {
                        wic.hide(WindowInsets.Type.ime());
                    }
                }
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

    public void setClipboardText(String text) {
        cachedClipboardText = text;
        runOnUiThread(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("FilmCraft", text));
                }
            } catch (Throwable ignored) {
            }
        });
    }

    public String getClipboardText() {
        return cachedClipboardText;
    }

    public void openExternalUrl(String url) {
        runOnUiThread(() -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
        });
    }

    private static boolean isTempName(String name) {
        return name.endsWith(".tmp") || name.endsWith(".craft_tmp") || name.startsWith(".");
    }

    private static long computeStamp(File file) {
        return (file.lastModified() << 20) ^ file.length();
    }

    @SuppressWarnings("deprecation")
    private void initSafSaveSync() {
        SharedPreferences prefs = getSharedPreferences(PREFS_SAF_SAVES, MODE_PRIVATE);
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getValue() instanceof String) {
                try {
                    String path = entry.getKey();
                    safSaveTargets.put(path, Uri.parse((String) entry.getValue()));
                    File f = new File(path);
                    if (f.exists()) {
                        safSaveStamps.put(path, computeStamp(f));
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        SharedPreferences treePrefs = getSharedPreferences(PREFS_SAF_TREES, MODE_PRIVATE);
        for (Map.Entry<String, ?> entry : treePrefs.getAll().entrySet()) {
            if (entry.getValue() instanceof String) {
                try {
                    safTreeTargets.put(entry.getKey(), Uri.parse((String) entry.getValue()));
                } catch (Throwable ignored) {
                }
            }
        }

        File savesDir = safSaveDir();
        safSaveObserver = new FileObserver(savesDir.getAbsolutePath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String path) {
                if (path != null && !isTempName(path)) {
                    String full = new File(savesDir, path).getAbsolutePath();
                    ioExecutor.execute(() -> syncOneSafTarget(full, true));
                }
            }
        };
        safSaveObserver.startWatching();

        File importsDir = safMirrorDir();
        safImportObserver = new FileObserver(importsDir.getAbsolutePath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String path) {
                if (path != null && !isTempName(path)) {
                    String full = new File(importsDir, path).getAbsolutePath();
                    ioExecutor.execute(() -> syncOneSafTarget(full, true));
                }
            }
        };
        safImportObserver.startWatching();

        syncScheduler.scheduleWithFixedDelay(() -> syncAllSafTargets(false), 700, 700, TimeUnit.MILLISECONDS);
    }

    private void flushSafSavesAsync() {
        if (!ioExecutor.isShutdown()) {
            ioExecutor.execute(() -> syncAllSafTargets(true));
        }
    }

    private void syncAllSafTargets(boolean forceFlush) {
        for (String localPath : safSaveTargets.keySet()) {
            syncOneSafTarget(localPath, forceFlush);
        }
        for (Map.Entry<String, Uri> entry : safTreeTargets.entrySet()) {
            File dir = new File(entry.getKey());
            if (dir.isDirectory()) {
                syncTreeDirectory(dir, entry.getValue(), forceFlush);
            }
        }
    }

    private void syncOneSafTarget(String localPath, boolean forceFlush) {
        Uri uri = safSaveTargets.get(localPath);
        if (uri == null) {
            return;
        }
        File file = new File(localPath);
        if (!file.exists() || isTempName(file.getName()) || file.length() <= 0) {
            return;
        }
        if (!forceFlush && (System.currentTimeMillis() - file.lastModified()) < 650L) {
            return;
        }
        long stamp = computeStamp(file);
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

    private void syncTreeDirectory(File rootDir, Uri treeUri, boolean forceFlush) {
        try {
            String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
            syncTreeFolderRecursive(rootDir, treeUri, rootDocUri, forceFlush);
        } catch (Throwable ignored) {
        }
    }

    private void syncTreeFolderRecursive(File localDir, Uri treeUri, Uri parentDocUri, boolean forceFlush) {
        File[] children = localDir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String name = child.getName();
            if (isTempName(name)) {
                continue;
            }
            if (child.isDirectory()) {
                Uri subDocUri = findOrCreateTreeChild(treeUri, parentDocUri, name, DocumentsContract.Document.MIME_TYPE_DIR);
                if (subDocUri != null) {
                    syncTreeFolderRecursive(child, treeUri, subDocUri, forceFlush);
                }
                continue;
            }
            if (child.length() <= 0) {
                continue;
            }
            if (!forceFlush && (System.currentTimeMillis() - child.lastModified()) < 650L) {
                continue;
            }
            String absPath = child.getAbsolutePath();
            long stamp = computeStamp(child);
            Long prev = safSaveStamps.get(absPath);
            if (prev != null && prev == stamp) {
                continue;
            }
            Uri targetUri = findOrCreateTreeChild(treeUri, parentDocUri, name, guessMimeFromName(name));
            if (targetUri == null) {
                continue;
            }
            try (InputStream in = new FileInputStream(child);
                 OutputStream out = getContentResolver().openOutputStream(targetUri, "wt")) {
                if (out != null) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                    safSaveStamps.put(absPath, stamp);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private Uri findOrCreateTreeChild(Uri treeUri, Uri parentDocUri, String displayName, String mimeType) {
        String parentDocId = DocumentsContract.getDocumentId(parentDocUri);
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        try (Cursor c = getContentResolver().query(
                childrenUri,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null,
                null,
                null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String docId = c.getString(0);
                    String existingName = c.getString(1);
                    if (displayName.equals(existingName) && docId != null) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return DocumentsContract.createDocument(getContentResolver(), parentDocUri, mimeType, displayName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String guessMimeFromName(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < name.length()) {
            String ext = name.substring(dot + 1).toLowerCase();
            String mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mapped != null && !mapped.isEmpty()) {
                return mapped;
            }
        }
        return "application/octet-stream";
    }

    public void openSafPicker(long ticket, boolean multiple, String mimeList) {
        runOnUiThread(() -> {
            int reqCode = REQ_OPEN_BASE | ((nextReq++) & REQ_MASK);
            pendingTickets.put(reqCode, ticket);

            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, reqCode);
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SHARED_FONTS) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                takePersistablePermissions(uri, false);
                getSharedPreferences(PREFS_SHARED_FONTS, MODE_PRIVATE).edit().putString("tree_uri", uri.toString()).apply();
                syncSharedFontsAsync(true);
            }
            return;
        }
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
            if (treeUri == null) {
                nativeOnSafCancelled(ticket);
                return;
            }
            takePersistablePermissions(treeUri, true);
            File dir = new File(safTreesDir(), "tree_" + ticket);
            dir.mkdirs();
            String dirPath = dir.getAbsolutePath();
            safTreeTargets.put(dirPath, treeUri);
            getSharedPreferences(PREFS_SAF_TREES, MODE_PRIVATE).edit().putString(dirPath, treeUri.toString()).apply();
            nativeOnSafOpened(ticket, new String[]{dirPath});
            return;
        }

        if (kind == REQ_SAVE_BASE) {
            Uri uri = data.getData();
            if (uri == null) {
                nativeOnSafCancelled(ticket);
                return;
            }
            takePersistablePermissions(uri, true);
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
                boolean writable = takePersistablePermissions(uri, true);
                File mirrored = copyUriToMirror(ticket, uri);
                if (mirrored != null) {
                    String localPath = mirrored.getAbsolutePath();
                    if (writable) {
                        safSaveStamps.put(localPath, computeStamp(mirrored));
                        safSaveTargets.put(localPath, uri);
                        getSharedPreferences(PREFS_SAF_SAVES, MODE_PRIVATE).edit().putString(localPath, uri.toString()).apply();
                    }
                    localPaths.add(localPath);
                }
            }
            nativeOnSafOpened(ticket, localPaths.toArray(new String[0]));
        });
    }

    private boolean takePersistablePermissions(Uri uri, boolean preferWrite) {
        if (preferWrite) {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                );
                return true;
            } catch (Throwable ignored) {
            }
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {
        }
        return false;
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

    private File safTreesDir() {
        File dir = new File(getFilesDir(), "saf_trees");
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

    private void cleanupOldSafMirrors() {
        ioExecutor.execute(() -> {
            try {
                File dir = new File(getFilesDir(), "saf_imports");
                File[] files = dir.listFiles();
                if (files == null) {
                    return;
                }
                long cutoff = System.currentTimeMillis() - (48L * 3600_000L);
                for (File f : files) {
                    if (!f.isFile() || f.lastModified() >= cutoff) {
                        continue;
                    }
                    if (safSaveTargets.containsKey(f.getAbsolutePath())) {
                        continue;
                    }
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        nativeOnKeyEvent(KeyEvent.KEYCODE_ESCAPE, true, 0);
        nativeOnKeyEvent(KeyEvent.KEYCODE_ESCAPE, false, 0);
        long now = System.currentTimeMillis();
        if (now - lastBackPressMs < 1800L) {
            nativeOnAppPause();
            flushSafSavesAsync();
            moveTaskToBack(true);
            return;
        }
        lastBackPressMs = now;
        Toast.makeText(this, "Volte novamente para sair (projeto salvo)", Toast.LENGTH_SHORT).show();
    }


    public void handleLinkAction(final int action) {
        if (craftLink != null) {
            craftLink.handleAction(action);
        }
    }
}
