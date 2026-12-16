package com.canon.tetherpro

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val ACTION_USB_PERMISSION = "com.canon.tetherpro.USB_PERMISSION"

    private lateinit var usbManager: UsbManager
    private lateinit var presetManager: PresetManager
    private lateinit var glPhotoView: GLSurfaceView
    private val renderer = GpuPhotoRenderer()

    private lateinit var tvStatus: TextView
    private lateinit var presetContainer: LinearLayout
    private lateinit var seekExposure: SeekBar
    private lateinit var seekContrast: SeekBar
    private lateinit var seekHighlights: SeekBar
    private lateinit var seekShadows: SeekBar
    private lateinit var seekClarity: SeekBar
    private lateinit var seekSaturation: SeekBar
    private lateinit var seekTemp: SeekBar
    private lateinit var seekTint: SeekBar

    private var controller: CanonPtpController? = null
    private var rawPhotoBytes: ByteArray? = null
    private var currentPreset = PhotoPreset(name = "Gốc")

    private val pickTestPhoto = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@launch
            onNewPhotoReceived(bytes, "Ảnh mẫu từ điện thoại")
        }
    }

    private val pickCubeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        showNameDialog("Đặt tên Preset .CUBE") { name ->
            val imported = presetManager.importCubePreset(uri, name)
            if (imported != null) {
                applyPresetToUi(imported)
                refreshPresetChips()
                Toast.makeText(this, "Đã nhập LUT: $name", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                    connectToCanon(device)
                } else {
                    tvStatus.text = "Chưa cấp quyền USB cho Canon 600D"
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        presetManager = PresetManager(this)

        bindViews()
        setupGlView()
        setupSlidersAndButtons()
        refreshPresetChips()

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        findCanonCamera()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        findCanonCamera()
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        glPhotoView = findViewById(R.id.glPhotoView)
        presetContainer = findViewById(R.id.presetContainer)
        seekExposure = findViewById(R.id.seekExposure)
        seekContrast = findViewById(R.id.seekContrast)
        seekHighlights = findViewById(R.id.seekHighlights)
        seekShadows = findViewById(R.id.seekShadows)
        seekClarity = findViewById(R.id.seekClarity)
        seekSaturation = findViewById(R.id.seekSaturation)
        seekTemp = findViewById(R.id.seekTemp)
        seekTint = findViewById(R.id.seekTint)
    }

    private fun setupGlView() {
        glPhotoView.setEGLContextClientVersion(2)
        glPhotoView.setRenderer(renderer)
        glPhotoView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    private fun setupSlidersAndButtons() {
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || sb == null) return
                val norm = (progress - 50) / 50f // -1.0 .. +1.0
                currentPreset = when (sb.id) {
                    seekExposure.id -> currentPreset.copy(exposure = norm * 2.0f)
                    seekContrast.id -> currentPreset.copy(contrast = 1.0f + norm * 0.6f)
                    seekHighlights.id -> currentPreset.copy(highlights = norm)
                    seekShadows.id -> currentPreset.copy(shadows = norm)
                    seekClarity.id -> currentPreset.copy(clarity = norm)
                    seekSaturation.id -> currentPreset.copy(saturation = 1.0f + norm)
                    seekTemp.id -> currentPreset.copy(temperature = norm * 0.25f)
                    seekTint.id -> currentPreset.copy(tint = norm * 0.25f)
                    else -> currentPreset
                }
                renderer.updatePreset(currentPreset)
                glPhotoView.requestRender()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }

        listOf(
            seekExposure, seekContrast, seekHighlights, seekShadows,
            seekClarity, seekSaturation, seekTemp, seekTint
        ).forEach { it.setOnSeekBarChangeListener(listener) }

        findViewById<TextView>(R.id.btnReset).setOnClickListener {
            applyPresetToUi(PhotoPreset(name = "Gốc"))
        }

        findViewById<Button>(R.id.btnTestPhoto).setOnClickListener {
            pickTestPhoto.launch(arrayOf("image/*"))
        }

        findViewById<Button>(R.id.btnSavePreset).setOnClickListener {
            showNameDialog("Lưu Preset riêng") { name ->
                val saved = currentPreset.copy(id = UUID.randomUUID().toString(), name = name)
                presetManager.saveCustomPreset(saved)
                refreshPresetChips()
                Toast.makeText(this, "Đã lưu Preset: $name", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnImportCube).setOnClickListener {
            pickCubeLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.btnExport).setOnClickListener {
            val bytes = rawPhotoBytes
            if (bytes == null) {
                Toast.makeText(this, "Chưa có ảnh để lưu!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Toast.makeText(this, "Đang xuất ảnh chất lượng cao...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch(Dispatchers.Default) {
                val ok = renderer.exportFullResToGallery(this@MainActivity, bytes, currentPreset)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "Đã lưu vào Thư viện/CanonTether!" else "Lỗi xuất ảnh",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun onNewPhotoReceived(photoBytes: ByteArray, sourceLabel: String) {
        rawPhotoBytes = photoBytes
        val preview = GpuPhotoRenderer.decodeScaledBitmap(photoBytes, 1600) ?: return
        renderer.setPreviewBitmap(preview)
        renderer.updatePreset(currentPreset)
        lifecycleScope.launch(Dispatchers.Main) {
            glPhotoView.requestRender()
            tvStatus.text = "$sourceLabel (${photoBytes.size / 1024} KB)"
        }
    }

    private fun applyPresetToUi(preset: PhotoPreset) {
        currentPreset = preset
        seekExposure.progress = ((preset.exposure / 2.0f) * 50 + 50).toInt().coerceIn(0, 100)
        seekContrast.progress = (((preset.contrast - 1.0f) / 0.6f) * 50 + 50).toInt().coerceIn(0, 100)
        seekHighlights.progress = (preset.highlights * 50 + 50).toInt().coerceIn(0, 100)
        seekShadows.progress = (preset.shadows * 50 + 50).toInt().coerceIn(0, 100)
        seekClarity.progress = (preset.clarity * 50 + 50).toInt().coerceIn(0, 100)
        seekSaturation.progress = ((preset.saturation - 1.0f) * 50 + 50).toInt().coerceIn(0, 100)
        seekTemp.progress = ((preset.temperature / 0.25f) * 50 + 50).toInt().coerceIn(0, 100)
        seekTint.progress = ((preset.tint / 0.25f) * 50 + 50).toInt().coerceIn(0, 100)
        renderer.updatePreset(currentPreset)
        glPhotoView.requestRender()
    }

    private fun refreshPresetChips() {
        presetContainer.removeAllViews()
        presetManager.loadPresets().forEach { preset ->
            val btn = Button(this).apply {
                text = preset.name
                textSize = 11f
                setOnClickListener { applyPresetToUi(preset) }
                setOnLongClickListener {
                    if (preset.id !in presetManager.builtInIds) {
                        presetManager.deletePreset(preset.id)
                        refreshPresetChips()
                        Toast.makeText(context, "Đã xóa ${preset.name}", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
            presetContainer.addView(btn)
        }
    }

    private fun findCanonCamera() {
        val canonDevice = usbManager.deviceList.values.firstOrNull { it.vendorId == 0x04A9 }
        if (canonDevice == null) {
            tvStatus.text = "Chưa thấy Canon 600D (bấm Ảnh mẫu để test)"
            return
        }
        if (usbManager.hasPermission(canonDevice)) {
            connectToCanon(canonDevice)
        } else {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(this, 0, intent, flags)
            usbManager.requestPermission(canonDevice, pendingIntent)
        }
    }

    private fun connectToCanon(device: UsbDevice) {
        controller?.stop()
        tvStatus.text = "Đã kết nối: ${device.productName ?: "Canon 600D"}"
        controller = CanonPtpController(usbManager, device) { bytes ->
            onNewPhotoReceived(bytes, "Canon 600D")
        }
        controller?.start(lifecycleScope)
    }

    private fun showNameDialog(title: String, onConfirm: (String) -> Unit) {
        val input = EditText(this).apply { hint = "Ví dụ: Nắng chiều 600D" }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) onConfirm(text)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        glPhotoView.onResume()
    }

    override fun onPause() {
        super.onPause()
        glPhotoView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller?.stop()
        unregisterReceiver(usbReceiver)
    }
}