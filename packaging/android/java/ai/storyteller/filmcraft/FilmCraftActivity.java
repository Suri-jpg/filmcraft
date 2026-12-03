package ai.storyteller.filmcraft;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FilmCraftActivity extends NativeActivity {
    static {
        System.loadLibrary("filmcraft_android");
    }

    private static final int REQ_OPEN_BASE = 0x10000;
    private static final int REQ_SAVE_BASE = 0x20000;
    private static final int REQ_MASK = 0xFFFF;

    private final ConcurrentHashMap<Integer, Long> pendingTickets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> pendingSaveNames = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private int nextReq = 1;
    private EditText imeBridge;
    private boolean resettingImeText = false;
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
    private static native void nativeAudioFill(float[] buffer);
    private static native void nativeOnSafeAreaInsets(int left, int top, int right, int bottom);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().takeInputQueue(null);
        nativeRegisterActivity(this);
        installImeBridge();
        applyTabletImmersiveMode();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyTabletImmersiveMode();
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
        imeBridge.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        imeBridge.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        imeBridge.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (resettingImeText || s.length() == 0) {
                    return;
                }
                String committed = s.toString();
                resettingImeText = true;
                s.clear();
                resettingImeText = false;
                nativeOnTextCommit(committed);
            }
        });
        addContentView(imeBridge, new ViewGroup.LayoutParams(2, 2));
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
        boolean textProducedByIme = event.getUnicodeChar() != 0
            && event.getKeyCode() != KeyEvent.KEYCODE_ENTER
            && event.getKeyCode() != KeyEvent.KEYCODE_DEL
            && event.getKeyCode() != KeyEvent.KEYCODE_FORWARD_DEL
            && event.getKeyCode() != KeyEvent.KEYCODE_TAB
            && event.getKeyCode() != KeyEvent.KEYCODE_DPAD_LEFT
            && event.getKeyCode() != KeyEvent.KEYCODE_DPAD_RIGHT
            && event.getKeyCode() != KeyEvent.KEYCODE_DPAD_UP
            && event.getKeyCode() != KeyEvent.KEYCODE_DPAD_DOWN;
        if (action == KeyEvent.ACTION_DOWN) {
            if (!textProducedByIme || event.isCtrlPressed() || event.isAltPressed()) {
                nativeOnKeyEvent(event.getKeyCode(), true, event.getMetaState());
            }
        } else if (action == KeyEvent.ACTION_UP) {
            if (!textProducedByIme || event.isCtrlPressed() || event.isAltPressed()) {
                nativeOnKeyEvent(event.getKeyCode(), false, event.getMetaState());
            }
        }
        return event.getKeyCode() == KeyEvent.KEYCODE_BACK ? super.dispatchKeyEvent(event) : true;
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

    public void setSoftKeyboardVisible(boolean visible) {
        runOnUiThread(() -> {
            if (imeBridge == null) {
                return;
            }
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) {
                return;
            }
            if (visible) {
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

    public synchronized void startAudioOut(int sampleRate, int channels) {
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
                nativeAudioFill(buf);
                if (!audioRunning) break;
                track.write(buf, 0, buf.length, AudioTrack.WRITE_BLOCKING);
            }
        }, "FilmCraftAudio");
        audioThread.start();
    }

    public synchronized void stopAudioOut() {
        audioRunning = false;
        if (audioTrack != null) {
            try { audioTrack.pause(); } catch (Throwable ignored) {}
            try { audioTrack.flush(); } catch (Throwable ignored) {}
        }
        if (audioThread != null) {
            try { audioThread.join(250); } catch (InterruptedException ignored) {}
            audioThread = null;
        }
        if (audioTrack != null) {
            try { audioTrack.stop(); } catch (Throwable ignored) {}
            try { audioTrack.release(); } catch (Throwable ignored) {}
            audioTrack = null;
        }
    }

    public String getClipboardText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) {
            return null;
        }
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return null;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        return text != null ? text.toString() : null;
    }

    public void openExternalUrl(String url) {
        runOnUiThread(() -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
        });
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

        if ((requestCode & REQ_SAVE_BASE) == REQ_SAVE_BASE) {
            Uri uri = data.getData();
            if (uri == null) {
                nativeOnSafCancelled(ticket);
                return;
            }
            String name = queryDisplayName(uri, saveName != null ? saveName : "Untitled.fcproj");
            File localFile = new File(safMirrorDir(), ticket + "_" + sanitizeName(name));
            nativeOnSafSaved(ticket, localFile.getAbsolutePath());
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
                File mirrored = copyUriToMirror(ticket, uri);
                if (mirrored != null) {
                    localPaths.add(mirrored.getAbsolutePath());
                }
            }
            nativeOnSafOpened(ticket, localPaths.toArray(new String[0]));
        });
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
        File dir = new File(getCacheDir(), "saf");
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
            byte[] buf = new byte[16384];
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
        try (Cursor c = getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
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
