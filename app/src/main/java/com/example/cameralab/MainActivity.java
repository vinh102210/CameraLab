package com.example.cameralab;

import android.Manifest;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.SeekBar;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.TorchState;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.mlkit.vision.MlKitAnalyzer;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.snackbar.Snackbar;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;

import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.example.cameralab.databinding.ActivityMainBinding;

public class MainActivity extends AppCompatActivity implements SensorEventListener {
    private static final String TAG = "CameraLab";
    private static final float SHAKE_THRESHOLD_G = 2.5f;
    private static final long SHAKE_GAP_MS = 1000;

    private ActivityMainBinding binding;
    private Camera camera;
    private ImageCapture imageCapture;
    private CameraSelector selector = CameraSelector.DEFAULT_BACK_CAMERA;
    private ExecutorService cameraExecutor;
    private BarcodeScanner scanner;

    private SensorManager sensorManager;
    private Sensor accelerometer, lightSensor, rotationSensor;
    private long lastShake = 0;
    private int heading = -1; // -1: chưa có dữ liệu la bàn

    private final ActivityResultLauncher<String[]> requestPermissions =
            registerForActivityResult(
                    new ActivityResultContracts.RequestMultiplePermissions(),
                    result -> {
                        if (hasPermissions()) startCamera();
                        else showPermissionDenied();
                    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        ViewCompat.setOnApplyWindowInsetsListener(binding.overlay, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        cameraExecutor = Executors.newSingleThreadExecutor();
        scanner = BarcodeScanning.getClient(new BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build());

        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT);
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (accelerometer == null) binding.tvXyz.setText("Máy không có gia tốc kế");
        if (lightSensor == null) binding.tvLight.setText("Máy không có cảm biến ánh sáng");
        if (rotationSensor == null) binding.tvCompass.setText("Máy không hỗ trợ la bàn");

        binding.btnCapture.setOnClickListener(v -> takePhoto());

        binding.btnSwitch.setOnClickListener(v -> {
            selector = (selector == CameraSelector.DEFAULT_BACK_CAMERA)
                    ? CameraSelector.DEFAULT_FRONT_CAMERA
                    : CameraSelector.DEFAULT_BACK_CAMERA;
            if (hasPermissions()) startCamera();
            else checkAndStart();
        });

        binding.btnTorch.setOnClickListener(v -> {
            if (camera == null || !camera.getCameraInfo().hasFlashUnit()) return;
            Integer state = camera.getCameraInfo().getTorchState().getValue();
            camera.getCameraControl().enableTorch(state == null || state != TorchState.ON);
        });

        binding.seekZoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (camera != null) camera.getCameraControl().setLinearZoom(progress / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });

        checkAndStart();
    }

    // ---------- Quyền ----------
    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            return new String[]{Manifest.permission.CAMERA,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE};
        }
        return new String[]{Manifest.permission.CAMERA};
    }

    private boolean hasPermissions() {
        for (String p : neededPermissions()) {
            if (ContextCompat.checkSelfPermission(this, p)
                    != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void checkAndStart() {
        if (hasPermissions()) {
            startCamera();
        } else if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            new AlertDialog.Builder(this)
                    .setTitle("Cần quyền Camera")
                    .setMessage("Ứng dụng cần camera để chụp ảnh và quét mã QR.")
                    .setPositiveButton("Đồng ý",
                            (d, w) -> requestPermissions.launch(neededPermissions()))
                    .setNegativeButton("Huỷ", (d, w) -> showPermissionDenied())
                    .show();
        } else {
            requestPermissions.launch(neededPermissions());
        }
    }

    private void showPermissionDenied() {
        binding.btnCapture.setEnabled(false);
        Snackbar.make(binding.getRoot(), "Chưa được cấp quyền", Snackbar.LENGTH_INDEFINITE)
                .setAction("Mở Cài đặt", v -> startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null))))
                .show();
    }

    // ---------- Camera + QR ----------
    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> future =
                ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(binding.previewView.getSurfaceProvider());
                imageCapture = new ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build();

                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();

                MlKitAnalyzer qrAnalyzer = new MlKitAnalyzer(
                        Collections.singletonList(scanner),
                        ImageAnalysis.COORDINATE_SYSTEM_ORIGINAL,
                        ContextCompat.getMainExecutor(this),
                        result -> {
                            List<Barcode> codes = result.getValue(scanner);
                            if (codes != null && !codes.isEmpty()) {
                                binding.tvQr.setText("QR: " + codes.get(0).getRawValue());
                            }
                        });

                analysis.setAnalyzer(cameraExecutor, image -> {
                    showLuma(image);
                    qrAnalyzer.analyze(image); // MlKitAnalyzer tự gọi image.close()
                });

                provider.unbindAll();
                camera = provider.bindToLifecycle(
                        this, selector, preview, imageCapture, analysis);

                binding.seekZoom.setProgress(0);
                binding.btnCapture.setEnabled(true);
                binding.btnTorch.setVisibility(
                        camera.getCameraInfo().hasFlashUnit() ? View.VISIBLE : View.GONE);
            } catch (Exception e) {
                Log.e(TAG, "Không mở được camera", e);
                Toast.makeText(this, "Không mở được camera", Toast.LENGTH_SHORT).show();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void showLuma(ImageProxy image) {
        // duplicate() để không làm lệch buffer mà ML Kit sẽ đọc
        ByteBuffer buffer = image.getPlanes()[0].getBuffer().duplicate();
        int count = buffer.remaining();
        long sum = 0;
        while (buffer.hasRemaining()) sum += (buffer.get() & 0xFF);
        double luma = (double) sum / count;
        runOnUiThread(() -> binding.tvLuma.setText(
                String.format(Locale.US, "Độ sáng khung hình: %.0f", luma)));
    }

    private void takePhoto() {
        if (imageCapture == null || !hasPermissions()) return;

        String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        if (heading >= 0) name += "_" + heading + "deg_" + directionName(heading);
        String fileName = name;

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/CameraLab");
        }
        ImageCapture.OutputFileOptions options = new ImageCapture.OutputFileOptions.Builder(
                getContentResolver(),
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values).build();

        imageCapture.takePicture(options, ContextCompat.getMainExecutor(this),
                new ImageCapture.OnImageSavedCallback() {
                    @Override
                    public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
                        Toast.makeText(MainActivity.this,
                                "Đã lưu: " + fileName, Toast.LENGTH_SHORT).show();
                    }
                    @Override
                    public void onError(@NonNull ImageCaptureException e) {
                        Log.e(TAG, "Lỗi chụp ảnh", e);
                    }
                });
    }

    // ---------- Sensor ----------
    @Override
    protected void onResume() {
        super.onResume();
        register(accelerometer);
        register(lightSensor);
        register(rotationSensor);
        if (camera == null && hasPermissions()) startCamera();
    }

    private void register(Sensor sensor) {
        if (sensor != null) {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        sensorManager.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        switch (event.sensor.getType()) {
            case Sensor.TYPE_LIGHT:
                binding.tvLight.setText(String.format(Locale.US,
                        "Cảm biến ánh sáng: %.0f lx", event.values[0]));
                break;
            case Sensor.TYPE_ROTATION_VECTOR:
                updateCompass(event.values);
                break;
            case Sensor.TYPE_ACCELEROMETER:
                float x = event.values[0], y = event.values[1], z = event.values[2];
                binding.tvXyz.setText(String.format(Locale.US,
                        "Gia tốc: x=%.1f  y=%.1f  z=%.1f", x, y, z));
                detectShake(x, y, z);
                break;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private void updateCompass(float[] vector) {
        float[] r = new float[9];
        float[] remapped = new float[9];
        float[] orientation = new float[3];
        SensorManager.getRotationMatrixFromVector(r, vector);

        // Máy dựng đứng (đang chụp): lấy hướng camera sau đang nhìn
        if (Math.abs(r[8]) < 0.7f) {
            SensorManager.remapCoordinateSystem(r,
                    SensorManager.AXIS_X, SensorManager.AXIS_Z, remapped);
            SensorManager.getOrientation(remapped, orientation);
        } else { // máy nằm ngang
            SensorManager.getOrientation(r, orientation);
        }

        heading = ((int) Math.round(Math.toDegrees(orientation[0])) + 360) % 360;
        binding.tvCompass.setText("Hướng: " + heading + "° " + directionName(heading));
        binding.tvArrow.setRotation(-heading); // mũi tên chỉ về hướng Bắc
    }

    private String directionName(int degrees) {
        String[] names = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        return names[Math.round(degrees / 45f) % 8];
    }

    private void detectShake(float x, float y, float z) {
        double g = Math.sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH;
        long now = SystemClock.elapsedRealtime();
        if (g > SHAKE_THRESHOLD_G && now - lastShake > SHAKE_GAP_MS) {
            lastShake = now;
            onShake();
        }
    }

    private void onShake() {
        Vibrator vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (vib != null && vib.hasVibrator()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(400, 255));
            } else {
                vib.vibrate(400);
            }
        }
        takePhoto();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cameraExecutor.shutdown();
        scanner.close();
    }
}