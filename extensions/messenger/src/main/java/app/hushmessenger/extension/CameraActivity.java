package app.hushmessenger.extension;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Built-in Camera2 viewfinder for the chat's camera button. Opens directly onto a live camera preview where tapping the
 * shutter takes a photo and holding the shutter (or switching to Video) records a video, then hands the captured file
 * back to Messenger's editor via {@link CameraProvider} under {@link #EXTERNAL_MEDIA_REQUEST}.
 */
public final class CameraActivity extends Activity {
    /** Messenger's request code for external media. The patch checks the chat fragment reads it. */
    static final int EXTERNAL_MEDIA_REQUEST = 1112;
    static final String KEY = "system_camera";
    /** Messenger copies captures right after return, so older files are leftovers. */
    static final long KEEP_MS = 10 * 60 * 1000L;
    /** The name of the capture last handed back to the chat, the only one Messenger's copy checks let through. */
    static volatile String handedBack;
    private static final java.security.SecureRandom NAMES = new java.security.SecureRandom();

    private static final String TAG = "HushMessenger";
    private static final int PERMISSION_CAMERA = 1;
    private static final int PERMISSION_AUDIO = 2;
    private static final long HOLD_TO_RECORD_MS = 300L;
    private static final long PRECAPTURE_TIMEOUT_MS = 1200L;

    private static final int FLASH_OFF = 0;
    private static final int FLASH_AUTO = 1;
    private static final int FLASH_ON = 2;

    private static final int STATE_PREVIEW = 0;
    private static final int STATE_WAITING_PRECAPTURE = 1;
    private static final int STATE_WAITING_NON_PRECAPTURE = 2;
    private static final int STATE_PICTURE_TAKEN = 3;

    private static final String STATE_FACING_FRONT = "hush_camera_front";
    private static final String STATE_VIDEO_MODE = "hush_camera_video_mode";
    private static final String STATE_FLASH = "hush_camera_flash";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread cameraThread;
    private Handler cameraHandler;

    private FrameLayout previewStage;
    private TextureView textureView;
    private View flashOverlay;
    private LinearLayout topBar;
    private LinearLayout timerPill;
    private TextView timerText;
    private ImageButton closeButton;
    private ImageButton flashButton;
    private LinearLayout bottomBar;
    private LinearLayout modeRow;
    private TextView photoTab;
    private TextView videoTab;
    private ShutterButton shutterButton;
    private ImageButton flipButton;

    private OrientationEventListener orientationListener;
    private int deviceOrientationDegrees;
    private boolean orientationKnown;

    private String backCameraId;
    private String frontCameraId;
    private String activeCameraId;
    private boolean facingFront;
    private boolean videoMode;
    private boolean askedAudio;
    private int flashMode = FLASH_OFF;
    private boolean flashSupported;
    private boolean aeAutoFlashSupported;
    private boolean aeAlwaysFlashSupported;
    private int sensorOrientation = 90;
    private int lensFacing = CameraCharacteristics.LENS_FACING_BACK;

    private Size photoSize = new Size(1600, 1200);
    private Size videoSize = new Size(1920, 1080);
    private Size holdVideoSize = new Size(1440, 1080);
    private Size previewSize = new Size(1440, 1080);

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private MediaRecorder mediaRecorder;
    private int captureState = STATE_PREVIEW;
    private int cameraGeneration;
    private boolean capturing;
    private boolean recording;
    private boolean recordingStarted;
    private boolean heldVideo;
    private File pendingPhoto;
    private File pendingVideo;
    private long recordingStartElapsed;
    private Object backCallback;

    private final Runnable precaptureTimeout = () -> {
        if (captureState == STATE_WAITING_PRECAPTURE || captureState == STATE_WAITING_NON_PRECAPTURE) {
            captureState = STATE_PICTURE_TAKEN;
            captureStillPicture();
        }
    };

    private final Runnable timerTick = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            long seconds = Math.max(0L, (SystemClock.elapsedRealtime() - recordingStartElapsed) / 1000L);
            timerText.setText(formatDuration(seconds));
            mainHandler.postDelayed(this, 500L);
        }
    };

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera();
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            configurePreviewLayout();
        }

        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            return true;
        }

        @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
    };

    /** The capture screen when Android knows it and its provider under this package's own name, otherwise null. */
    static Intent captureIntent(Context context) {
        String own = context.getPackageName();
        Intent intent = new Intent().setClassName(own, CameraActivity.class.getName());
        PackageManager packages = context.getPackageManager();
        ResolveInfo screen = packages.resolveActivity(intent, 0);
        ProviderInfo provider = packages.resolveContentProvider(own + CameraProvider.AUTHORITY_SUFFIX, 0);
        // A Root Mount install keeps the stock manifest, so neither exists there and Messenger's camera stays.
        if (screen == null || screen.activityInfo == null || !own.equals(screen.activityInfo.packageName) ||
            provider == null || !own.equals(provider.packageName) || !CameraProvider.class.getName().equals(provider.name)) return null;
        return intent;
    }

    static boolean isCapture(Context context, Intent intent) {
        ComponentName target = intent == null ? null : intent.getComponent();
        return context != null && target != null && context.getPackageName().equals(target.getPackageName()) &&
            CameraActivity.class.getName().equals(target.getClassName());
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            facingFront = state.getBoolean(STATE_FACING_FRONT, false);
            videoMode = state.getBoolean(STATE_VIDEO_MODE, false);
            flashMode = state.getInt(STATE_FLASH, FLASH_OFF);
        }
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setResult(RESULT_CANCELED);
        setContentView(buildUi());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback = BackNavigation.register(this, this::cancelAndFinish);
        }

        orientationListener = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;
                int snapped = ((orientation + 45) / 90 * 90) % 360;
                // Convert CW phone tilt into Surface.ROTATION_* degrees.
                deviceOrientationDegrees = (360 - snapped) % 360;
                orientationKnown = true;
            }
        };

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, PERMISSION_CAMERA);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        startCameraThread();
        if (orientationListener != null && orientationListener.canDetectOrientation()) {
            orientationListener.enable();
        }
        if (!isFinishing() && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && textureView.isAvailable()) {
            openCamera();
        }
    }

    @Override protected void onPause() {
        if (shutterButton != null) shutterButton.cancelPendingHold();
        if (orientationListener != null) orientationListener.disable();
        if (recording) stopRecording(false);
        closeCamera();
        stopCameraThread();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(STATE_FACING_FRONT, facingFront);
        state.putBoolean(STATE_VIDEO_MODE, videoMode);
        state.putInt(STATE_FLASH, flashMode);
    }

    @Override protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback != null) {
            BackNavigation.unregister(this, backCallback);
            backCallback = null;
        }
        deleteFileQuietly(pendingPhoto);
        deleteFileQuietly(pendingVideo);
        pendingPhoto = null;
        pendingVideo = null;
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == PERMISSION_CAMERA) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                if (textureView.isAvailable()) openCamera();
            } else {
                give("camera_permission");
            }
        }
    }

    private View buildUi() {
        SettingsText text = new SettingsText(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewStage = new FrameLayout(this);
        previewStage.setBackgroundColor(Color.BLACK);
        previewStage.addOnLayoutChangeListener((v, left, top, right, bottom, oLeft, oTop, oRight, oBottom) -> {
            if ((right - left) != (oRight - oLeft) || (bottom - top) != (oBottom - oTop)) {
                previewStage.post(this::configurePreviewLayout);
            }
        });
        textureView = new TextureView(this);
        textureView.setSurfaceTextureListener(surfaceListener);
        previewStage.addView(textureView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        root.addView(previewStage, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        flashOverlay = new View(this);
        flashOverlay.setBackgroundColor(Color.WHITE);
        flashOverlay.setAlpha(0f);
        flashOverlay.setVisibility(View.GONE);
        root.addView(flashOverlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top controls bar
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable topShade = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {0x88000000, 0x00000000});
        topBar.setBackground(topShade);

        closeButton = circleIconButton(42, "camera_close", "Close", new CloseDrawable(this));
        closeButton.setOnClickListener(v -> cancelAndFinish());
        topBar.addView(closeButton, new LinearLayout.LayoutParams(dp(42), dp(42)));

        FrameLayout centerTop = new FrameLayout(this);
        timerPill = new LinearLayout(this);
        timerPill.setOrientation(LinearLayout.HORIZONTAL);
        timerPill.setGravity(Gravity.CENTER_VERTICAL);
        timerPill.setTag("camera_timer");
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0x99000000);
        pillBg.setCornerRadius(dp(16));
        timerPill.setBackground(pillBg);
        timerPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        timerPill.setVisibility(View.INVISIBLE);

        View recDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFFFF3B30);
        recDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.setMarginEnd(dp(8));
        timerPill.addView(recDot, dotLp);

        timerText = new TextView(this);
        timerText.setTextColor(Color.WHITE);
        timerText.setTextSize(14f);
        timerText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerText.setText(formatDuration(0L));
        timerPill.addView(timerText);

        centerTop.addView(timerPill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        LinearLayout.LayoutParams centerTopLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(centerTop, centerTopLp);

        flashButton = circleIconButton(42, "camera_flash", "Flash", new FlashDrawable(this));
        flashButton.setOnClickListener(v -> toggleFlash());
        topBar.addView(flashButton, new LinearLayout.LayoutParams(dp(42), dp(42)));

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(topBar, topLp);

        // Bottom controls bar
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable bottomShade = new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[] {0xCC000000, 0x00000000});
        bottomBar.setBackground(bottomShade);

        modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER);
        photoTab = modeTabView(text.get("camera_photo"), "camera_mode_photo", false);
        videoTab = modeTabView(text.get("camera_video"), "camera_mode_video", true);
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabLp.setMargins(dp(6), 0, dp(6), 0);
        modeRow.addView(photoTab, tabLp);
        modeRow.addView(videoTab, new LinearLayout.LayoutParams(tabLp));

        LinearLayout.LayoutParams modeRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modeRowLp.bottomMargin = dp(20);
        bottomBar.addView(modeRow, modeRowLp);

        LinearLayout shutterRow = new LinearLayout(this);
        shutterRow.setOrientation(LinearLayout.HORIZONTAL);
        shutterRow.setGravity(Gravity.CENTER_VERTICAL);

        View leftSpacer = new View(this);
        shutterRow.addView(leftSpacer, new LinearLayout.LayoutParams(dp(48), dp(48)));

        FrameLayout shutterSlot = new FrameLayout(this);
        shutterButton = new ShutterButton(this);
        shutterButton.setTag("camera_shutter");
        shutterButton.setContentDescription(text.get("camera_photo"));
        shutterSlot.addView(shutterButton, new FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER));
        shutterRow.addView(shutterSlot, new LinearLayout.LayoutParams(0, dp(76), 1f));

        flipButton = circleIconButton(48, "camera_flip", "Flip camera", new FlipDrawable(this));
        flipButton.setOnClickListener(v -> flipCamera());
        shutterRow.addView(flipButton, new LinearLayout.LayoutParams(dp(48), dp(48)));

        bottomBar.addView(shutterRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams bottomLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(bottomBar, bottomLp);

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int insetLeft;
            int insetTop;
            int insetRight;
            int insetBottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                insetLeft = sys.left;
                insetTop = sys.top;
                insetRight = sys.right;
                insetBottom = sys.bottom;
            } else {
                insetLeft = insets.getSystemWindowInsetLeft();
                insetTop = insets.getSystemWindowInsetTop();
                insetRight = insets.getSystemWindowInsetRight();
                insetBottom = insets.getSystemWindowInsetBottom();
            }
            topBar.setPadding(dp(16) + insetLeft, dp(12) + insetTop, dp(16) + insetRight, dp(16));
            bottomBar.setPadding(dp(24) + insetLeft, dp(16), dp(24) + insetRight, dp(24) + insetBottom);
            return insets;
        });
        topBar.setPadding(dp(16), dp(16), dp(16), dp(16));
        bottomBar.setPadding(dp(24), dp(16), dp(24), dp(28));

        updateUiControls();
        return root;
    }

    private ImageButton circleIconButton(int sizeDp, String tag, String description, Drawable icon) {
        ImageButton button = new ImageButton(this);
        button.setTag(tag);
        button.setContentDescription(description);
        button.setImageDrawable(icon);
        button.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x66000000);
        button.setBackground(bg);
        int pad = dp(9);
        button.setPadding(pad, pad, pad, pad);
        return button;
    }

    private TextView modeTabView(String label, String tag, boolean isVideo) {
        TextView tab = new TextView(this);
        tab.setTag(tag);
        tab.setText(label);
        tab.setTextSize(14f);
        tab.setPadding(dp(16), dp(7), dp(16), dp(7));
        tab.setOnClickListener(v -> setVideoMode(isVideo));
        return tab;
    }

    private void setVideoMode(boolean enableVideo) {
        if (videoMode == enableVideo || recording || capturing) return;
        videoMode = enableVideo;
        if (videoMode && !askedAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askedAudio = true;
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, PERMISSION_AUDIO);
        }
        if (videoMode && flashMode == FLASH_AUTO) {
            flashMode = FLASH_OFF;
        }
        updateUiControls();
        reopenPreviewSession();
    }

    private void toggleFlash() {
        if (!flashSupported || capturing) return;
        if (videoMode) {
            flashMode = flashMode == FLASH_ON ? FLASH_OFF : FLASH_ON;
        } else {
            flashMode = (flashMode + 1) % 3;
        }
        updateUiControls();
        applyPreviewSettings();
    }

    private void flipCamera() {
        if (recording || capturing || backCameraId == null || frontCameraId == null) return;
        facingFront = !facingFront;
        closeCamera();
        if (textureView.isAvailable()) openCamera();
    }

    private void updateUiControls() {
        if (photoTab != null) styleTab(photoTab, !videoMode);
        if (videoTab != null) styleTab(videoTab, videoMode);
        if (flashButton != null) {
            flashButton.setVisibility(flashSupported ? View.VISIBLE : View.INVISIBLE);
            flashButton.invalidateDrawable(flashButton.getDrawable());
        }
        if (flipButton != null) {
            boolean canFlip = backCameraId != null && frontCameraId != null && !recording;
            flipButton.setVisibility(canFlip ? View.VISIBLE : View.INVISIBLE);
        }
        if (modeRow != null) {
            modeRow.setVisibility(recording ? View.INVISIBLE : View.VISIBLE);
        }
        if (timerPill != null) {
            timerPill.setVisibility(recording ? View.VISIBLE : View.INVISIBLE);
        }
        if (shutterButton != null) {
            shutterButton.setContentDescription(new SettingsText(this).get(videoMode ? "camera_video" : "camera_photo"));
            shutterButton.invalidate();
        }
    }

    private void styleTab(TextView tab, boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(selected ? 0x33FFFFFF : Color.TRANSPARENT);
        tab.setBackground(bg);
        tab.setTextColor(selected ? Color.WHITE : 0xB3FFFFFF);
        tab.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
    }

    private void startCameraThread() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("HushCamera2");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    private void stopCameraThread() {
        HandlerThread thread = cameraThread;
        if (thread == null) return;
        cameraThread = null;
        cameraHandler = null;
        thread.quitSafely();
    }

    @SuppressLint("MissingPermission")
    private void openCamera() {
        if (isFinishing() || isDestroyed() || cameraDevice != null) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        startCameraThread();
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            give("camera_missing");
            return;
        }
        try {
            discoverCameras(manager);
            activeCameraId = facingFront ? (frontCameraId != null ? frontCameraId : backCameraId)
                : (backCameraId != null ? backCameraId : frontCameraId);
            if (activeCameraId == null) {
                give("camera_missing");
                return;
            }
            CameraCharacteristics chars = manager.getCameraCharacteristics(activeCameraId);
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 90;
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
            lensFacing = facing != null ? facing : CameraCharacteristics.LENS_FACING_BACK;
            flashSupported = Boolean.TRUE.equals(chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            readSupportedAeModes(chars);

            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                give("camera_failed");
                return;
            }
            photoSize = choosePhotoSize(map.getOutputSizes(android.graphics.ImageFormat.JPEG));
            Size[] recSizes = map.getOutputSizes(MediaRecorder.class);
            videoSize = chooseVideoSize(recSizes, 16.0 / 9.0);
            Size[] previewSizes = map.getOutputSizes(SurfaceTexture.class);
            previewSize = choosePreviewSize(previewSizes, videoMode ? videoSize : photoSize);
            holdVideoSize = chooseVideoSize(recSizes, (double) previewSize.getWidth() / previewSize.getHeight());
            if (imageReader != null) imageReader.close();
            imageReader = ImageReader.newInstance(photoSize.getWidth(), photoSize.getHeight(), android.graphics.ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(reader -> saveCapturedImage(reader), cameraHandler);

            configurePreviewLayout();
            updateUiControls();

            final int generation = ++cameraGeneration;
            manager.openCamera(activeCameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    mainHandler.post(() -> {
                        if (generation != cameraGeneration || isFinishing() || isDestroyed()) {
                            camera.close();
                            return;
                        }
                        cameraDevice = camera;
                        createPreviewSession();
                    });
                }

                @Override public void onDisconnected(CameraDevice camera) {
                    mainHandler.post(() -> {
                        if (cameraDevice == camera) {
                            cameraDevice = null;
                        }
                        camera.close();
                    });
                }

                @Override public void onError(CameraDevice camera, int error) {
                    mainHandler.post(() -> {
                        if (cameraDevice == camera) {
                            cameraDevice = null;
                        }
                        camera.close();
                        Settings.hookFailedPrivately(KEY, "Can't open the phone's camera", new IllegalStateException("Camera error " + error));
                        give("camera_failed");
                    });
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException error) {
            Settings.hookFailedPrivately(KEY, "Can't open the phone's camera", error);
            give("camera_failed");
        }
    }

    private void discoverCameras(CameraManager manager) throws CameraAccessException {
        backCameraId = null;
        frontCameraId = null;
        String fallback = null;
        for (String id : manager.getCameraIdList()) {
            if (fallback == null) fallback = id;
            CameraCharacteristics chars = manager.getCameraCharacteristics(id);
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK && backCameraId == null) {
                backCameraId = id;
            } else if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT && frontCameraId == null) {
                frontCameraId = id;
            }
        }
        if (backCameraId == null && frontCameraId == null && fallback != null) {
            backCameraId = fallback;
        }
    }

    private void readSupportedAeModes(CameraCharacteristics chars) {
        aeAutoFlashSupported = false;
        aeAlwaysFlashSupported = false;
        int[] modes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        if (modes == null) return;
        for (int mode : modes) {
            if (mode == CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH) aeAutoFlashSupported = true;
            else if (mode == CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH) aeAlwaysFlashSupported = true;
        }
    }

    private void reopenPreviewSession() {
        if (cameraDevice == null || activeCameraId == null || !textureView.isAvailable()) return;
        try {
            CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            CameraCharacteristics chars = manager == null ? null : manager.getCameraCharacteristics(activeCameraId);
            StreamConfigurationMap map = chars == null ? null : chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                previewSize = choosePreviewSize(map.getOutputSizes(SurfaceTexture.class), videoMode ? videoSize : photoSize);
                holdVideoSize = chooseVideoSize(map.getOutputSizes(MediaRecorder.class), (double) previewSize.getWidth() / previewSize.getHeight());
                configurePreviewLayout();
            }
        } catch (CameraAccessException ignored) {}
        createPreviewSession();
    }

    private void createPreviewSession() {
        CameraDevice camera = cameraDevice;
        ImageReader reader = imageReader;
        if (camera == null || reader == null || !textureView.isAvailable() || isFinishing()) return;
        closePreviewSession();
        SurfaceTexture texture = textureView.getSurfaceTexture();
        if (texture == null) return;
        texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
        Surface previewSurface = new Surface(texture);
        final int generation = cameraGeneration;
        try {
            camera.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    mainHandler.post(() -> {
                        if (cameraDevice == null || generation != cameraGeneration || isFinishing()) {
                            safeCloseSession(session);
                            return;
                        }
                        captureSession = session;
                        captureState = STATE_PREVIEW;
                        applyPreviewSettings();
                    });
                }

                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    mainHandler.post(() -> {
                        if (generation == cameraGeneration) give("camera_failed");
                    });
                }
            }, cameraHandler);
        } catch (CameraAccessException | IllegalStateException error) {
            Settings.hookFailedPrivately(KEY, "Can't configure camera preview", error);
            give("camera_failed");
        }
    }

    private void applyPreviewSettings() {
        CameraDevice camera = cameraDevice;
        CameraCaptureSession session = captureSession;
        SurfaceTexture texture = textureView == null ? null : textureView.getSurfaceTexture();
        if (camera == null || session == null || texture == null || isFinishing()) return;
        try {
            int template = recording || videoMode ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW;
            CaptureRequest.Builder builder = camera.createCaptureRequest(template);
            builder.addTarget(new Surface(texture));
            if (recording && mediaRecorder != null) {
                builder.addTarget(mediaRecorder.getSurface());
            }
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                recording || videoMode ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            applyFlashToBuilder(builder, recording || videoMode);
            session.setRepeatingRequest(builder.build(), stillCaptureCallback, cameraHandler);
        } catch (CameraAccessException | IllegalStateException error) {
            Log.w(TAG, "Can't update preview settings", error);
        }
    }

    private void applyFlashToBuilder(CaptureRequest.Builder builder, boolean forVideo) {
        if (!flashSupported) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            return;
        }
        if (forVideo) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.FLASH_MODE, flashMode == FLASH_ON ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            return;
        }
        if (flashMode == FLASH_AUTO && aeAutoFlashSupported) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
        } else if (flashMode == FLASH_ON && aeAlwaysFlashSupported) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
        } else if (flashMode == FLASH_ON) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE);
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
        }
    }

    private final CameraCaptureSession.CaptureCallback stillCaptureCallback = new CameraCaptureSession.CaptureCallback() {
        private void process(CaptureResult result) {
            if (captureState == STATE_WAITING_PRECAPTURE) {
                Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE ||
                    ae == CaptureRequest.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED) {
                    captureState = STATE_WAITING_NON_PRECAPTURE;
                    if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED) {
                        triggerStillOnMain();
                    }
                }
            } else if (captureState == STATE_WAITING_NON_PRECAPTURE) {
                Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                if (ae == null || ae != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                    triggerStillOnMain();
                }
            }
        }

        private void triggerStillOnMain() {
            captureState = STATE_PICTURE_TAKEN;
            mainHandler.removeCallbacks(precaptureTimeout);
            mainHandler.post(CameraActivity.this::captureStillPicture);
        }

        @Override public void onCaptureProgressed(CameraCaptureSession session, CaptureRequest request, CaptureResult partialResult) {
            process(partialResult);
        }

        @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request, TotalCaptureResult result) {
            process(result);
        }
    };

    private void onShutterTap() {
        if (capturing) return;
        if (videoMode) {
            if (recording) stopRecording(true);
            else startRecording();
        } else if (!recording) {
            takePicture();
        }
    }

    private void takePicture() {
        if (capturing || recording || cameraDevice == null || captureSession == null || imageReader == null) return;
        try {
            pendingPhoto = createCaptureFile(false);
        } catch (IOException error) {
            Settings.hookFailedPrivately(KEY, "Can't create photo file", error);
            give("camera_failed");
            return;
        }
        capturing = true;
        playShutterFlash();
        boolean needsPrecapture = flashSupported && (flashMode == FLASH_AUTO || flashMode == FLASH_ON)
            && (aeAutoFlashSupported || aeAlwaysFlashSupported);
        if (!needsPrecapture) {
            captureState = STATE_PICTURE_TAKEN;
            captureStillPicture();
            return;
        }
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            SurfaceTexture texture = textureView.getSurfaceTexture();
            if (texture == null) {
                captureStillPicture();
                return;
            }
            builder.addTarget(new Surface(texture));
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            applyFlashToBuilder(builder, false);
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            captureState = STATE_WAITING_PRECAPTURE;
            mainHandler.removeCallbacks(precaptureTimeout);
            mainHandler.postDelayed(precaptureTimeout, PRECAPTURE_TIMEOUT_MS);
            captureSession.capture(builder.build(), stillCaptureCallback, cameraHandler);
        } catch (CameraAccessException | IllegalStateException error) {
            mainHandler.removeCallbacks(precaptureTimeout);
            captureStillPicture();
        }
    }

    private void captureStillPicture() {
        CameraDevice camera = cameraDevice;
        CameraCaptureSession session = captureSession;
        ImageReader reader = imageReader;
        if (camera == null || session == null || reader == null || isFinishing()) {
            capturing = false;
            deleteFileQuietly(pendingPhoto);
            pendingPhoto = null;
            return;
        }
        try {
            CaptureRequest.Builder captureBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            captureBuilder.addTarget(reader.getSurface());
            captureBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            applyFlashToBuilder(captureBuilder, false);
            captureBuilder.set(CaptureRequest.JPEG_ORIENTATION, computeOutputOrientation());
            session.capture(captureBuilder.build(), new CameraCaptureSession.CaptureCallback() {}, cameraHandler);
        } catch (CameraAccessException | IllegalStateException error) {
            capturing = false;
            deleteFileQuietly(pendingPhoto);
            pendingPhoto = null;
            Settings.hookFailedPrivately(KEY, "Can't capture photo", error);
            give("camera_failed");
        }
    }

    private void saveCapturedImage(ImageReader reader) {
        File output = pendingPhoto;
        Image image = null;
        try {
            image = reader.acquireNextImage();
            if (image == null || output == null) return;
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            try (FileOutputStream stream = new FileOutputStream(output)) {
                stream.write(bytes);
            }
            mainHandler.post(() -> {
                if (pendingPhoto == output) pendingPhoto = null;
                deliverResult(output);
            });
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Can't save captured photo", error);
            mainHandler.post(() -> {
                capturing = false;
                deleteFileQuietly(output);
                if (pendingPhoto == output) pendingPhoto = null;
                give("camera_failed");
            });
        } finally {
            if (image != null) image.close();
        }
    }

    private void startRecording() {
        CameraDevice camera = cameraDevice;
        if (recording || capturing || camera == null || !textureView.isAvailable()) return;
        SurfaceTexture texture = textureView.getSurfaceTexture();
        if (texture == null) return;
        Size targetVideoSize = videoMode ? videoSize : holdVideoSize;
        if (targetVideoSize == null) targetVideoSize = videoSize;
        if (!videoMode && targetVideoSize != null) {
            try {
                CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
                CameraCharacteristics chars = manager == null ? null : manager.getCameraCharacteristics(activeCameraId);
                StreamConfigurationMap map = chars == null ? null : chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    Size updatedPreview = choosePreviewSize(map.getOutputSizes(SurfaceTexture.class), targetVideoSize);
                    if (!updatedPreview.equals(previewSize)) {
                        previewSize = updatedPreview;
                        configurePreviewLayout();
                    }
                }
            } catch (CameraAccessException ignored) {}
        }

        try {
            pendingVideo = createCaptureFile(true);
            closePreviewSession();
            mediaRecorder = buildMediaRecorder(pendingVideo, targetVideoSize);
            mediaRecorder.prepare();
        } catch (IOException | RuntimeException error) {
            Settings.hookFailedPrivately(KEY, "Can't start video recording", error);
            releaseMediaRecorder();
            deleteFileQuietly(pendingVideo);
            pendingVideo = null;
            recording = false;
            heldVideo = false;
            updateUiControls();
            createPreviewSession();
            Toast.makeText(this, new SettingsText(this).get("camera_failed"), Toast.LENGTH_LONG).show();
            return;
        }

        recording = true;
        recordingStarted = false;
        recordingStartElapsed = SystemClock.elapsedRealtime();
        timerText.setText(formatDuration(0L));
        updateUiControls();

        texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
        Surface previewSurface = new Surface(texture);
        Surface recorderSurface = mediaRecorder.getSurface();
        final int generation = cameraGeneration;
        try {
            camera.createCaptureSession(Arrays.asList(previewSurface, recorderSurface), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    mainHandler.post(() -> {
                        if (!recording || cameraDevice == null || generation != cameraGeneration || mediaRecorder == null || isFinishing()) {
                            safeCloseSession(session);
                            return;
                        }
                        captureSession = session;
                        try {
                            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                            builder.addTarget(previewSurface);
                            builder.addTarget(recorderSurface);
                            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                            applyFlashToBuilder(builder, true);
                            session.setRepeatingRequest(builder.build(), null, cameraHandler);
                            mediaRecorder.start();
                            recordingStarted = true;
                            recordingStartElapsed = SystemClock.elapsedRealtime();
                            mainHandler.removeCallbacks(timerTick);
                            mainHandler.post(timerTick);
                        } catch (CameraAccessException | RuntimeException error) {
                            Settings.hookFailedPrivately(KEY, "Can't record video", error);
                            stopRecording(false);
                        }
                    });
                }

                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    mainHandler.post(() -> stopRecording(false));
                }
            }, cameraHandler);
        } catch (CameraAccessException | IllegalStateException error) {
            Settings.hookFailedPrivately(KEY, "Can't start recording session", error);
            stopRecording(false);
        }
    }

    private MediaRecorder buildMediaRecorder(File output, Size size) {
        MediaRecorder recorder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ? new MediaRecorder(this) : new MediaRecorder();
        boolean recordAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (recordAudio) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setOutputFile(output);
        int bitrate = size.getWidth() >= 1920 ? 10_000_000 : (size.getWidth() >= 1280 ? 6_000_000 : 3_000_000);
        recorder.setVideoEncodingBitRate(bitrate);
        recorder.setVideoFrameRate(30);
        recorder.setVideoSize(size.getWidth(), size.getHeight());
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        if (recordAudio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(128_000);
            recorder.setAudioSamplingRate(48_000);
        }
        recorder.setOrientationHint(computeOutputOrientation());
        return recorder;
    }

    private void stopRecording(boolean save) {
        if (!recording && mediaRecorder == null) return;
        mainHandler.removeCallbacks(timerTick);
        boolean wasStarted = recordingStarted;
        recording = false;
        recordingStarted = false;
        heldVideo = false;
        CameraCaptureSession session = captureSession;
        if (session != null) {
            try {
                session.stopRepeating();
                session.abortCaptures();
            } catch (CameraAccessException | IllegalStateException ignored) {}
        }
        boolean stoppedCleanly = false;
        if (mediaRecorder != null && wasStarted) {
            try {
                mediaRecorder.stop();
                stoppedCleanly = true;
            } catch (RuntimeException shortOrFailed) {
                Log.w(TAG, "Video stop failed", shortOrFailed);
            }
        }
        releaseMediaRecorder();
        File recorded = pendingVideo;
        pendingVideo = null;
        if (save && stoppedCleanly && recorded != null && recorded.isFile() && recorded.length() > 0) {
            deliverResult(recorded);
            return;
        }
        deleteFileQuietly(recorded);
        updateUiControls();
        if (!isFinishing() && !isDestroyed()) {
            createPreviewSession();
        }
    }

    private void releaseMediaRecorder() {
        MediaRecorder recorder = mediaRecorder;
        mediaRecorder = null;
        if (recorder == null) return;
        try {
            recorder.reset();
        } catch (RuntimeException ignored) {}
        try {
            recorder.release();
        } catch (RuntimeException ignored) {}
    }

    private File createCaptureFile(boolean video) throws IOException {
        File folder = CameraProvider.directory(this);
        removeLeftovers(folder, System.currentTimeMillis());
        if (!folder.mkdirs() && !folder.isDirectory()) throw new IOException("No camera folder");
        return freshFile(folder, video);
    }

    /**
     * A new empty capture file in [folder] under a random name. A name from the clock could be guessed and made first, and
     * two captures in the same millisecond would want the same one.
     */
    static File freshFile(File folder, boolean video) throws IOException {
        for (int tries = 0; tries < 8; tries++) {
            long number = NAMES.nextLong() & Long.MAX_VALUE;
            File next = new File(folder, (video ? CameraProvider.VIDEO : "IMG_") + number + (video ? ".mp4" : ".jpg"));
            if (next.createNewFile()) return next;
        }
        throw new IOException("No free name for the photo");
    }

    /** Hands a completed capture in {@link CameraProvider} back to Messenger's editor. */
    void deliverResult(File taken) {
        if (isFinishing() || isDestroyed()) return;
        if (taken == null || !taken.isFile() || taken.length() <= 0) {
            deleteFileQuietly(taken);
            give("camera_failed");
            return;
        }
        Uri uri = CameraProvider.uriFor(this, taken);
        handedBack = taken.getName();
        setResult(RESULT_OK, new Intent().setDataAndType(uri, CameraProvider.typeOf(taken.getName()))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        finish();
    }

    private void cancelAndFinish() {
        if (shutterButton != null) shutterButton.cancelPendingHold();
        if (recording) stopRecording(false);
        deleteFileQuietly(pendingPhoto);
        deleteFileQuietly(pendingVideo);
        pendingPhoto = null;
        pendingVideo = null;
        setResult(RESULT_CANCELED);
        finish();
    }

    private void closePreviewSession() {
        CameraCaptureSession session = captureSession;
        captureSession = null;
        safeCloseSession(session);
    }

    private static void safeCloseSession(CameraCaptureSession session) {
        if (session == null) return;
        try {
            session.close();
        } catch (IllegalStateException | SecurityException ignored) {}
    }

    private void closeCamera() {
        cameraGeneration++;
        mainHandler.removeCallbacks(precaptureTimeout);
        closePreviewSession();
        releaseMediaRecorder();
        CameraDevice camera = cameraDevice;
        cameraDevice = null;
        if (camera != null) camera.close();
        ImageReader reader = imageReader;
        imageReader = null;
        if (reader != null) reader.close();
    }

    private void playShutterFlash() {
        if (flashOverlay == null) return;
        flashOverlay.animate().cancel();
        flashOverlay.setAlpha(0.45f);
        flashOverlay.setVisibility(View.VISIBLE);
        flashOverlay.animate().alpha(0f).setDuration(140L).setListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                flashOverlay.setVisibility(View.GONE);
            }
        }).start();
    }

    private void configurePreviewLayout() {
        if (previewStage == null || textureView == null || previewSize == null) return;
        int stageW = previewStage.getWidth();
        int stageH = previewStage.getHeight();
        if (stageW <= 0 || stageH <= 0) return;

        int rotation = getDisplayRotation();
        boolean swapped = ((sensorOrientation + rotationDegrees(rotation)) % 180) != 0;
        int visualW = swapped ? previewSize.getHeight() : previewSize.getWidth();
        int visualH = swapped ? previewSize.getWidth() : previewSize.getHeight();

        int targetW;
        int targetH;
        if (stageW * (long) visualH > stageH * (long) visualW) {
            targetH = stageH;
            targetW = Math.max(1, (int) Math.round(stageH * (double) visualW / visualH));
        } else {
            targetW = stageW;
            targetH = Math.max(1, (int) Math.round(stageW * (double) visualH / visualW));
        }

        ViewGroup.LayoutParams current = textureView.getLayoutParams();
        if (current == null || current.width != targetW || current.height != targetH) {
            textureView.setLayoutParams(new FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER));
        }

        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0f, 0f, targetW, targetH);
        RectF bufferRect = new RectF(0f, 0f, previewSize.getHeight(), previewSize.getWidth());
        float centerX = viewRect.centerX();
        float centerY = viewRect.centerY();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max((float) targetH / previewSize.getHeight(), (float) targetW / previewSize.getWidth());
            matrix.postScale(scale, scale, centerX, centerY);
            matrix.postRotate(90f * (rotation - 2), centerX, centerY);
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY);
        }
        textureView.setTransform(matrix);
    }

    @SuppressWarnings("deprecation")
    private int getDisplayRotation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                android.view.Display display = getDisplay();
                if (display != null) return display.getRotation();
            } catch (UnsupportedOperationException ignored) {}
        }
        android.hardware.display.DisplayManager dm =
            (android.hardware.display.DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        android.view.Display fallback = dm != null ? dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
        if (fallback == null) {
            WindowManager wm = getWindowManager();
            fallback = wm != null ? wm.getDefaultDisplay() : null;
        }
        return fallback != null ? fallback.getRotation() : Surface.ROTATION_0;
    }

    private int computeOutputOrientation() {
        int degrees = orientationKnown ? deviceOrientationDegrees : rotationDegrees(getDisplayRotation());
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            return (sensorOrientation + degrees) % 360;
        }
        return (sensorOrientation - degrees + 360) % 360;
    }

    private static int rotationDegrees(int surfaceRotation) {
        switch (surfaceRotation) {
            case Surface.ROTATION_90: return 90;
            case Surface.ROTATION_180: return 180;
            case Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    static Size choosePhotoSize(Size[] choices) {
        if (choices == null || choices.length == 0) return new Size(1600, 1200);
        Size best43 = null;
        Size bestAny = null;
        for (Size option : choices) {
            if (option.getWidth() > 4096 || option.getHeight() > 4096) continue;
            long area = (long) option.getWidth() * option.getHeight();
            if (area > 12_500_000L) continue;
            double ratio = (double) option.getWidth() / option.getHeight();
            if (Math.abs(ratio - (4.0 / 3.0)) < 0.05 && (best43 == null || area > (long) best43.getWidth() * best43.getHeight())) {
                best43 = option;
            }
            if (bestAny == null || area > (long) bestAny.getWidth() * bestAny.getHeight()) {
                bestAny = option;
            }
        }
        if (best43 != null) return best43;
        if (bestAny != null) return bestAny;
        Size smallest = choices[0];
        for (Size option : choices) {
            if ((long) option.getWidth() * option.getHeight() < (long) smallest.getWidth() * smallest.getHeight()) smallest = option;
        }
        return smallest;
    }

    static Size chooseVideoSize(Size[] choices, double targetRatio) {
        if (choices == null || choices.length == 0) return new Size(1280, 720);
        Size bestMatch = null;
        Size bestBounded = null;
        for (Size option : choices) {
            if (option.getWidth() > 1920 || option.getHeight() > 1080) continue;
            long area = (long) option.getWidth() * option.getHeight();
            double ratio = (double) option.getWidth() / option.getHeight();
            if (Math.abs(ratio - targetRatio) < 0.05) {
                if (bestMatch == null || area > (long) bestMatch.getWidth() * bestMatch.getHeight()) {
                    bestMatch = option;
                }
            }
            if (bestBounded == null || area > (long) bestBounded.getWidth() * bestBounded.getHeight()) {
                bestBounded = option;
            }
        }
        if (bestMatch != null) return bestMatch;
        if (bestBounded != null) return bestBounded;
        return choices[choices.length - 1];
    }

    static Size choosePreviewSize(Size[] choices, Size targetAspect) {
        if (choices == null || choices.length == 0) return new Size(1280, 720);
        double targetRatio = targetAspect.getHeight() == 0 ? (4.0 / 3.0) : (double) targetAspect.getWidth() / targetAspect.getHeight();
        Size bestRatio = null;
        Size closest = choices[0];
        double minDiff = Double.MAX_VALUE;
        for (Size option : choices) {
            if (option.getWidth() > 1920 || option.getHeight() > 1920) continue;
            double ratio = (double) option.getWidth() / option.getHeight();
            double diff = Math.abs(ratio - targetRatio);
            long area = (long) option.getWidth() * option.getHeight();
            if (diff < 0.03) {
                if (bestRatio == null || area > (long) bestRatio.getWidth() * bestRatio.getHeight()) {
                    bestRatio = option;
                }
            }
            if (diff < minDiff || (Math.abs(diff - minDiff) < 0.001 && area > (long) closest.getWidth() * closest.getHeight())) {
                minDiff = diff;
                closest = option;
            }
        }
        return bestRatio != null ? bestRatio : closest;
    }

    /** Ends with no capture, so the chat stays as it was. */
    private void give(String message) {
        if (isFinishing() || isDestroyed()) return;
        deleteFileQuietly(pendingPhoto);
        deleteFileQuietly(pendingVideo);
        pendingPhoto = null;
        pendingVideo = null;
        Toast.makeText(this, new SettingsText(this).get(message), Toast.LENGTH_LONG).show();
        setResult(RESULT_CANCELED);
        finish();
    }

    private static void deleteFileQuietly(File file) {
        if (file != null && !file.delete() && file.exists()) {
            Log.w(TAG, "Can't remove an unused camera capture");
        }
    }

    static void removeLeftovers(File folder, long now) {
        File[] files = folder.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (now - file.lastModified() > KEEP_MS && !file.delete() && file.exists()) {
                Log.w(TAG, "Can't remove an old camera photo");
            }
        }
    }

    private static String formatDuration(long seconds) {
        return String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L);
    }

    private int dp(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private static final class BackNavigation {
        static Object register(Activity activity, Runnable onBack) {
            android.window.OnBackInvokedCallback callback = onBack::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                (android.window.OnBackInvokedCallback) callback);
        }
    }

    private final class ShutterButton extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF innerRect = new RectF();
        private boolean pressed;
        private final Runnable holdRunnable = () -> {
            if (!videoMode && !recording && !capturing && pressed) {
                heldVideo = true;
                startRecording();
            }
        };

        ShutterButton(Context context) {
            super(context);
            setClickable(true);
            setFocusable(true);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(4));
            fillPaint.setStyle(Paint.Style.FILL);
        }

        void cancelPendingHold() {
            removeCallbacks(holdRunnable);
            pressed = false;
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!isEnabled()) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressed = true;
                    heldVideo = false;
                    invalidate();
                    if (!videoMode && !recording) {
                        postDelayed(holdRunnable, HOLD_TO_RECORD_MS);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    removeCallbacks(holdRunnable);
                    pressed = false;
                    invalidate();
                    if (heldVideo) {
                        stopRecording(true);
                    } else {
                        performClick();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(holdRunnable);
                    pressed = false;
                    invalidate();
                    if (heldVideo) {
                        stopRecording(false);
                    }
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override public boolean performClick() {
            super.performClick();
            onShutterTap();
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float outerRadius = Math.min(cx, cy) - ringPaint.getStrokeWidth();
            ringPaint.setColor(recording ? 0xFFFF3B30 : Color.WHITE);
            canvas.drawCircle(cx, cy, outerRadius, ringPaint);

            if (recording) {
                fillPaint.setColor(0xFFFF3B30);
                float half = outerRadius * 0.42f;
                innerRect.set(cx - half, cy - half, cx + half, cy + half);
                float corner = dp(6);
                canvas.drawRoundRect(innerRect, corner, corner, fillPaint);
            } else {
                fillPaint.setColor(videoMode ? 0xFFFF3B30 : Color.WHITE);
                float scale = pressed ? 0.88f : 1f;
                canvas.drawCircle(cx, cy, outerRadius * 0.80f * scale, fillPaint);
            }
        }
    }

    private final class CloseDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CloseDrawable(Context context) {
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(Math.max(2f, 2.2f * context.getResources().getDisplayMetrics().density));
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float inset = Math.min(b.width(), b.height()) * 0.25f;
            canvas.drawLine(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset, paint);
            canvas.drawLine(b.right - inset, b.top + inset, b.left + inset, b.bottom - inset, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private final class FlipDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();
        private final Path arrow = new Path();

        FlipDrawable(Context context) {
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(Math.max(2f, 2f * context.getResources().getDisplayMetrics().density));
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float inset = Math.min(w, h) * 0.16f;
            arcBounds.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            canvas.drawArc(arcBounds, -155f, 125f, false, paint);
            canvas.drawArc(arcBounds, 25f, 125f, false, paint);

            float cx = arcBounds.centerX();
            float cy = arcBounds.centerY();
            float r = arcBounds.width() / 2f;
            float tip = Math.min(w, h) * 0.16f;

            // Arrowheads at -30 deg and 150 deg
            drawHead(canvas, (float) (cx + r * Math.cos(Math.toRadians(-30))),
                (float) (cy + r * Math.sin(Math.toRadians(-30))), tip, -120f);
            drawHead(canvas, (float) (cx + r * Math.cos(Math.toRadians(150))),
                (float) (cy + r * Math.sin(Math.toRadians(150))), tip, 60f);
        }

        private void drawHead(Canvas canvas, float x, float y, float size, float angleDeg) {
            double rad = Math.toRadians(angleDeg);
            arrow.reset();
            arrow.moveTo((float) (x + size * Math.cos(rad - 0.65)), (float) (y + size * Math.sin(rad - 0.65)));
            arrow.lineTo(x, y);
            arrow.lineTo((float) (x + size * Math.cos(rad + 0.65)), (float) (y + size * Math.sin(rad + 0.65)));
            canvas.drawPath(arrow, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private final class FlashDrawable extends Drawable {
        private final Paint boltPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint slashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path bolt = new Path();

        FlashDrawable(Context context) {
            float d = context.getResources().getDisplayMetrics().density;
            boltPaint.setStyle(Paint.Style.FILL);
            badgePaint.setColor(Color.WHITE);
            badgePaint.setTextAlign(Paint.Align.CENTER);
            badgePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            badgePaint.setTextSize(8.5f * d);
            slashPaint.setColor(Color.WHITE);
            slashPaint.setStyle(Paint.Style.STROKE);
            slashPaint.setStrokeCap(Paint.Cap.ROUND);
            slashPaint.setStrokeWidth(Math.max(2f, 2f * d));
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float l = b.left;
            float t = b.top;
            float w = b.width();
            float h = b.height();
            bolt.reset();
            bolt.moveTo(l + w * 0.56f, t + h * 0.12f);
            bolt.lineTo(l + w * 0.24f, t + h * 0.54f);
            bolt.lineTo(l + w * 0.48f, t + h * 0.54f);
            bolt.lineTo(l + w * 0.40f, t + h * 0.88f);
            bolt.lineTo(l + w * 0.74f, t + h * 0.44f);
            bolt.lineTo(l + w * 0.50f, t + h * 0.44f);
            bolt.close();

            if (flashMode == FLASH_ON) {
                boltPaint.setColor(0xFFFFD60A);
                canvas.drawPath(bolt, boltPaint);
            } else if (flashMode == FLASH_AUTO) {
                boltPaint.setColor(Color.WHITE);
                canvas.drawPath(bolt, boltPaint);
                canvas.drawText("A", l + w * 0.78f, t + h * 0.84f, badgePaint);
            } else {
                boltPaint.setColor(0xB3FFFFFF);
                canvas.drawPath(bolt, boltPaint);
                canvas.drawLine(l + w * 0.18f, t + h * 0.18f, l + w * 0.82f, t + h * 0.82f, slashPaint);
            }
        }

        @Override public void setAlpha(int alpha) {
            boltPaint.setAlpha(alpha);
            badgePaint.setAlpha(alpha);
            slashPaint.setAlpha(alpha);
        }

        @Override public void setColorFilter(ColorFilter cf) {
            boltPaint.setColorFilter(cf);
            badgePaint.setColorFilter(cf);
            slashPaint.setColorFilter(cf);
        }

        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
