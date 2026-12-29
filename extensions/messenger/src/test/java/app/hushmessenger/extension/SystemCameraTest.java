package app.hushmessenger.extension;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Arrays;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class SystemCameraTest {
    static final byte[] PHOTO = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
    Application app;
    CameraProvider provider;

    @Before public void reset() {
        app = RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        Settings.preferences.edit().clear().commit();
        Settings.activeAt.clear();
        CrashGuard.resetForTests();
        provider = Robolectric.setupContentProvider(CameraProvider.class, app.getPackageName() + CameraProvider.AUTHORITY_SUFFIX);
        CameraActivity.handedBack = null;
        File[] left = CameraProvider.directory(app).listFiles();
        if (left != null) for (File file : left) assertTrue(file.delete());
    }

    /** A photo the camera app wrote into the capture folder. */
    private File captured(String name) throws Exception {
        File folder = CameraProvider.directory(app);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        File photo = new File(folder, name);
        try (FileOutputStream out = new FileOutputStream(photo)) {
            out.write(PHOTO);
        }
        return photo;
    }

    @Test public void onlyItsOwnSwitchSendsTheCameraButtonToThePhonesCamera() {
        Intent stock = new Intent().setClassName(app.getPackageName(), "com.facebook.messaging.montage.composer.MontageComposerActivity");
        assertSame(stock, Settings.systemCamera(stock));
        assertEquals(7377, Settings.cameraRequestCode(stock, 7377));
        assertEquals(0, Settings.lastActive("system_camera"));
        Settings.preferences.edit().putBoolean("system_camera", true).commit();
        Intent capture = Settings.systemCamera(stock);
        assertEquals(new ComponentName(app.getPackageName(), CameraActivity.class.getName()), capture.getComponent());
        assertEquals("Messenger reads the photo back the way it reads one picked in another app", 1112, Settings.cameraRequestCode(capture, 7377));
        assertEquals(7377, Settings.cameraRequestCode(stock, 7377));
        assertTrue(Settings.lastActive("system_camera") > 0);
        assertNull(Settings.systemCamera(null));
        Settings.preferences.edit().putBoolean("paused", true).commit();
        assertSame("Pause brings Messenger's camera back", stock, Settings.systemCamera(stock));
    }

    @Test public void theLauncherSwapsOnlyTheChatCamerasMarkedLaunch() {
        Settings.hookErrors.clear();
        Settings.preferences.edit().putBoolean("system_camera", true).commit();
        // A story reply starts the same screen with the same request code through the same launcher, without the mark.
        Intent storyReply = new Intent().setClassName(app.getPackageName(), "com.facebook.messaging.montage.composer.MontageComposerActivity");
        assertSame(storyReply, Settings.chatCamera(storyReply));
        assertEquals(7376, Settings.cameraRequestCode(storyReply, 7376));
        assertEquals(0, Settings.lastActive("system_camera"));
        assertNull(Settings.chatCamera(null));

        android.os.Bundle extras = new android.os.Bundle();
        extras.putString("trigger2", "thread");
        Settings.markChatCamera(extras);
        Settings.markChatCapture(extras);
        Settings.markChatCamera(null);
        Intent chat = new Intent().setClassName(app.getPackageName(), "com.facebook.messaging.montage.composer.MontageComposerActivity")
            .putExtras(extras);
        Intent capture = Settings.chatCamera(chat);
        assertEquals(new ComponentName(app.getPackageName(), CameraActivity.class.getName()), capture.getComponent());
        assertEquals(1112, Settings.cameraRequestCode(capture, 7376));
        assertTrue(Settings.lastActive("system_camera") > 0);
        assertFalse("The mark comes off the launch", chat.hasExtra(Settings.CHAT_CAMERA_MARK));
        assertFalse(chat.hasExtra(Settings.CHAT_CAPTURE_MARK));

        Settings.preferences.edit().putBoolean("system_camera", false).commit();
        Intent again = new Intent(chat).putExtras(extras);
        assertSame("Off gets Messenger's camera, with its extras as they were", again, Settings.chatCamera(again));
        assertFalse(again.hasExtra(Settings.CHAT_CAMERA_MARK));
        assertEquals("thread", again.getStringExtra("trigger2"));
        assertEquals(7376, Settings.cameraRequestCode(again, 7376));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void editorLaunchesKeepTheirPayloadWhenTheSharedChatFactoryIsMarked() {
        for (int mode = 0; mode < 3; mode++) {
            Settings.preferences.edit().putBoolean("system_camera", mode != 0).putBoolean("paused", mode == 2).commit();
            android.os.Bundle base = new android.os.Bundle();
            base.putString("trigger2", "messenger_montage_media_picker");
            Settings.markChatCamera(base);
            for (String editor : new String[] {"gallery-photo", "gallery-video", "attachment"}) {
                android.os.Bundle perLaunch = new android.os.Bundle();
                perLaunch.putString("editor", editor);
                perLaunch.putParcelable("selected", Uri.parse("content://media/" + editor));
                Intent intent = new Intent().setClassName(app.getPackageName(), "com.facebook.messaging.montage.composer.MontageComposerActivity")
                    .putExtras(base).putExtras(perLaunch);
                assertSame(intent, Settings.chatCamera(intent));
                assertEquals(editor, intent.getStringExtra("editor"));
                assertEquals(Uri.parse("content://media/" + editor), intent.getParcelableExtra("selected"));
                assertEquals(7376, Settings.cameraRequestCode(intent, 7376));
                assertFalse(intent.hasExtra(Settings.CHAT_CAMERA_MARK));
                assertFalse(intent.hasExtra(Settings.CHAT_CAPTURE_MARK));
            }
            assertEquals(0, Settings.lastActive("system_camera"));
        }
    }

    @Test public void captureEventWithoutTheChatFactoryKeepsStoryAndNoteLaunchesNative() {
        Settings.preferences.edit().putBoolean("system_camera", true).commit();
        android.os.Bundle extras = new android.os.Bundle();
        Settings.markChatCapture(extras);
        Settings.markChatCapture(null);
        Intent intent = new Intent().putExtras(extras);
        assertSame(intent, Settings.chatCamera(intent));
        assertEquals(0, Settings.lastActive("system_camera"));
        assertFalse(intent.hasExtra(Settings.CHAT_CAPTURE_MARK));
    }

    @Test public void onlyTheCaptureScreensOwnPhotoPassesTheChatsSourceCheck() throws Exception {
        Settings.hookErrors.clear();
        File file = captured("IMG_1791657600000.jpg");
        Uri photo = CameraProvider.uriFor(app, file);
        assertNotNull(CameraProvider.fileFor(app, photo));
        assertFalse("Nothing was handed back yet", Settings.trustCapturedPhoto(photo));
        CameraActivity.handedBack = file.getName();
        assertTrue(Settings.trustCapturedPhoto(photo));
        // Anything else gets Messenger's own answer: another capture in the same folder, other providers, other files
        // in ours, and file URIs.
        assertFalse(Settings.trustCapturedPhoto(CameraProvider.uriFor(app, captured("IMG_1791657600001.jpg"))));
        assertFalse(Settings.trustCapturedPhoto(null));
        assertFalse(Settings.trustCapturedPhoto(Uri.parse("content://media/external/images/media/12")));
        assertFalse(Settings.trustCapturedPhoto(Uri.parse("content://" + app.getPackageName() + ".provider/IMG_1791657600000.jpg")));
        assertFalse(Settings.trustCapturedPhoto(photo.buildUpon().appendPath("x").build()));
        assertFalse(Settings.trustCapturedPhoto(Uri.parse("file:///data/data/" + app.getPackageName() + "/IMG_1791657600000.jpg")));
        // Once the file is gone, its name alone doesn't pass.
        assertTrue(file.delete());
        assertFalse(Settings.trustCapturedPhoto(photo));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void onlyTheCaptureScreensOwnPhotoPassesTheOpensOwnFileCheck() throws Exception {
        Settings.hookErrors.clear();
        File file = captured("IMG_1791657600000.jpg");
        Uri photo = CameraProvider.uriFor(app, file);
        assertTrue("Not handed back, so Messenger still refuses its own file", Settings.internalFile(true, photo));
        CameraActivity.handedBack = file.getName();
        assertFalse(Settings.internalFile(true, photo));
        // Every other file Messenger owns is still refused, and a file it doesn't own stays allowed.
        assertTrue(Settings.internalFile(true, Uri.parse("content://" + app.getPackageName() + ".provider/IMG_1791657600000.jpg")));
        assertTrue(Settings.internalFile(true, null));
        assertFalse(Settings.internalFile(false, photo));
        assertFalse(Settings.internalFile(false, Uri.parse("content://media/external/images/media/12")));
        assertTrue(Settings.hookErrors.isEmpty());
    }

    @Test public void theCapturedPhotoOrVideoComesBackDirectlyForMessengerToRead() throws Exception {
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA);
        File photo = captured("IMG_1791657600000.jpg");
        Uri photoUri = CameraProvider.uriFor(app, photo);
        try (ActivityController<CameraActivity> controller = Robolectric.buildActivity(CameraActivity.class).setup()) {
            ShadowActivity screen = shadowOf(controller.get());
            assertNull("No Photo/Video AlertDialog should open", org.robolectric.shadows.ShadowDialog.getLatestDialog());
            assertNull("No external camera app is launched", screen.getNextStartedActivityForResult());
            controller.get().deliverResult(photo);
            assertTrue(controller.get().isFinishing());
            assertEquals(Activity.RESULT_OK, screen.getResultCode());
            Intent result = screen.getResultIntent();
            assertEquals(photoUri, result.getData());
            assertEquals("image/jpeg", result.getType());
            assertEquals("image/jpeg", provider.getType(result.getData()));
            assertEquals(photo.getName(), CameraActivity.handedBack);
            assertTrue("The chat's copy checks let this photo through", Settings.trustCapturedPhoto(result.getData()));
            assertFalse(Settings.internalFile(true, result.getData()));
            byte[] read = new byte[PHOTO.length + 1];
            try (ParcelFileDescriptor descriptor = provider.openFile(result.getData(), "r");
                 FileInputStream in = new FileInputStream(descriptor.getFileDescriptor())) {
                assertEquals(PHOTO.length, in.read(read));
            }
            assertArrayEquals(PHOTO, Arrays.copyOf(read, PHOTO.length));
        }

        File video = captured("VID_1791657600001.mp4");
        Uri videoUri = CameraProvider.uriFor(app, video);
        try (ActivityController<CameraActivity> controller = Robolectric.buildActivity(CameraActivity.class).setup()) {
            ShadowActivity screen = shadowOf(controller.get());
            controller.get().deliverResult(video);
            assertEquals(Activity.RESULT_OK, screen.getResultCode());
            Intent result = screen.getResultIntent();
            assertEquals(videoUri, result.getData());
            assertEquals("video/mp4", result.getType());
            assertEquals("video/mp4", provider.getType(videoUri));
            assertTrue(Settings.trustCapturedPhoto(videoUri));
        }

        // Nothing but a capture name in the provider's own folder opens.
        String authority = "content://" + app.getPackageName() + CameraProvider.AUTHORITY_SUFFIX;
        assertNull(CameraProvider.fileFor(app, Uri.parse(authority + "/..%2Fshared_prefs%2Fhushmessenger.xml")));
        assertNull(CameraProvider.fileFor(app, Uri.parse(authority + "/IMG_1.jpg/extra")));
        assertNull(CameraProvider.fileFor(app, Uri.parse("content://other.app" + CameraProvider.AUTHORITY_SUFFIX + "/IMG_1.jpg")));
    }

    @Test public void cameraViewfinderDrawsDirectlyAndClosesCleanly() {
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA);
        try (ActivityController<CameraActivity> controller = Robolectric.buildActivity(CameraActivity.class).setup()) {
            CameraActivity activity = controller.get();
            ShadowActivity screen = shadowOf(activity);
            assertNull("No Photo/Video AlertDialog should open", org.robolectric.shadows.ShadowDialog.getLatestDialog());
            assertNull("CameraActivity owns the viewfinder directly", screen.getNextStartedActivityForResult());
            android.view.View root = activity.getWindow().getDecorView();
            assertNotNull(root.findViewWithTag("camera_shutter"));
            assertNotNull(root.findViewWithTag("camera_mode_photo"));
            assertNotNull(root.findViewWithTag("camera_mode_video"));
            android.view.View close = root.findViewWithTag("camera_close");
            assertNotNull(close);
            close.performClick();
            assertTrue(activity.isFinishing());
            assertEquals(Activity.RESULT_CANCELED, screen.getResultCode());
            assertNull("A cancelled session never sets handedBack", CameraActivity.handedBack);
        }
    }

    @Test public void deniedCameraPermissionClosesWithGuidanceToast() {
        try (ActivityController<CameraActivity> controller = Robolectric.buildActivity(CameraActivity.class).setup()) {
            CameraActivity activity = controller.get();
            ShadowActivity screen = shadowOf(activity);
            assertFalse(activity.isFinishing());
            activity.onRequestPermissionsResult(1, new String[] {android.Manifest.permission.CAMERA},
                new int[] {android.content.pm.PackageManager.PERMISSION_DENIED});
            assertTrue(activity.isFinishing());
            assertEquals(Activity.RESULT_CANCELED, screen.getResultCode());
            assertEquals(new SettingsText(app).get("camera_permission"), org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
        }
    }

    @Test public void chooserSelectsAppropriatePhotoVideoAndPreviewSizes() {
        android.util.Size[] sizes = {
            new android.util.Size(4000, 3000),
            new android.util.Size(4032, 3024),
            new android.util.Size(1920, 1080),
            new android.util.Size(1440, 1080),
            new android.util.Size(1280, 720),
        };
        assertEquals(new android.util.Size(4032, 3024), CameraActivity.choosePhotoSize(sizes));
        assertEquals(new android.util.Size(1920, 1080), CameraActivity.chooseVideoSize(sizes, 16.0 / 9.0));
        assertEquals(new android.util.Size(1440, 1080), CameraActivity.chooseVideoSize(sizes, 4.0 / 3.0));
        assertEquals(new android.util.Size(1440, 1080), CameraActivity.choosePreviewSize(sizes, new android.util.Size(4032, 3024)));
        assertEquals(new android.util.Size(1920, 1080), CameraActivity.choosePreviewSize(sizes, new android.util.Size(1920, 1080)));
    }

    @Test public void theProviderOpensTheCaptureOnlyForReadingOrWritingIt() throws Exception {
        Uri uri = CameraProvider.uriFor(app, captured("IMG_7.jpg"));
        for (String mode : new String[] {"r", "w", "wt", "rw", "rwt"}) provider.openFile(uri, mode).close();
        for (String mode : new String[] {"wa", "rwa", "", "x", null})
            assertThrows(String.valueOf(mode), java.io.FileNotFoundException.class, () -> provider.openFile(uri, mode));
        // Before Android attaches it, the provider has no context and answers nothing rather than fail.
        CameraProvider unattached = new CameraProvider();
        assertThrows(java.io.FileNotFoundException.class, () -> unattached.openFile(uri, "r"));
        assertNull(unattached.getType(uri));
        assertNull(unattached.query(uri, null, null, null, null));
    }

    @Test public void eachCaptureGetsItsOwnRandomName() throws Exception {
        File folder = CameraProvider.directory(app);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        java.util.Set<String> names = new java.util.HashSet<>();
        for (int i = 0; i < 50; i++) {
            File capture = CameraActivity.freshFile(folder, i % 2 == 1);
            assertTrue(capture.isFile());
            assertEquals(0, capture.length());
            assertTrue(capture.getName(), names.add(capture.getName()));
            assertEquals("Its provider serves the name", capture, CameraProvider.fileFor(app, CameraProvider.uriFor(app, capture)));
        }
    }
}
