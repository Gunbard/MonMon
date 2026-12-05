package com.honksoft.monmon

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.hardware.usb.UsbDevice
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ScaleGestureDetector.SimpleOnScaleGestureListener
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Chronometer
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.honksoft.monmon.FullscreenActivity.Companion.AUTO_HIDE
import com.honksoft.monmon.FullscreenActivity.Companion.AUTO_HIDE_DELAY_MILLIS
import com.honksoft.monmon.MainActivity.Companion.REQUIRED_PERMISSIONS
import com.honksoft.monmon.databinding.ActivityFullscreenBinding
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.widget.AspectRatioSurfaceView
import kotlinx.coroutines.launch
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar

/**
 * Activity for Live View of Device
 */
class FullscreenActivity : AppCompatActivity() {
  private val hideHandler = Handler(Looper.myLooper()!!)
  private var cameraHelper: ICameraHelper? = null
  private var recorder: MediaRecorder? = null
  private var isRecording = false
  private var saveToSd = false
  private var reduceRes = false
  private var highQuality = false
  private var recorderSurface = MediaCodec.createPersistentInputSurface()
  private var currentVideoUri: Uri? = null
  private lateinit var recordingTimer: Chronometer
  private lateinit var binding: ActivityFullscreenBinding
  private lateinit var fullscreenContent: TextView
  private lateinit var fullscreenContentControls: LinearLayout
  private lateinit var cameraViewMain: AspectRatioSurfaceView
  private lateinit var cameraOverlay: ImageView
  private lateinit var imageTools: ImageTools
  private lateinit var scaleGestureDetector: ScaleGestureDetector
  private lateinit var panGestureDetector: GestureDetector

  fun Float.map(inMin: Float, inMax: Float, outMin: Float, outMax: Float): Float {
    return (this - inMin) * (outMax - outMin) / (inMax - inMin) + outMin
  }

  private val activityResultLauncher =
    registerForActivityResult(
      ActivityResultContracts.RequestMultiplePermissions()
    )
    { permissions ->
      // Handle Permission granted/rejected
      var permissionGranted = true
      permissions.entries.forEach {
        if (it.key in REQUIRED_PERMISSIONS && it.value == false) {
          permissionGranted = false
        }
      }
      if (!permissionGranted) {
        Toast.makeText(
          baseContext,
          "Permission request denied",
          Toast.LENGTH_SHORT
        ).show()
      } else {
        initCameraHelper()
      }
    }

  @SuppressLint("InlinedApi")
  private val hidePart2Runnable = Runnable {
    // Delayed removal of status and navigation bar
    if (Build.VERSION.SDK_INT >= 30) {
      fullscreenContent.windowInsetsController?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
    } else {
      // Note that some of these constants are new as of API 16 (Jelly Bean)
      // and API 19 (KitKat). It is safe to use them, as they are inlined
      // at compile-time and do nothing on earlier devices.
      fullscreenContent.systemUiVisibility =
        View.SYSTEM_UI_FLAG_LOW_PROFILE or
        View.SYSTEM_UI_FLAG_FULLSCREEN or
        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
    }
  }
  private val showPart2Runnable = Runnable {
    // Delayed display of UI elements
    supportActionBar?.show()
    fullscreenContentControls.visibility = View.VISIBLE
  }
  private var isFullscreen: Boolean = false

  private var isPinching = false

  private val hideRunnable = Runnable { hide() }

  private fun requestPermissions() {
    activityResultLauncher.launch(REQUIRED_PERMISSIONS)
  }

  private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
    ContextCompat.checkSelfPermission(
      baseContext, it
    ) == PackageManager.PERMISSION_GRANTED
  }
  private fun createVideoOutputFileDescriptor(): FileDescriptor? {
    val df: DateFormat = SimpleDateFormat("yyyyMMdd_HH-mm-ss")
    val timeStamp = df.format(Calendar.getInstance().time)
    val fileName = "MONMON_${timeStamp}.mp4"

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val sdCardVolume = getRemovableStorageVolumeName()
      val collectionUri = if (sdCardVolume != null && saveToSd) {
        Log.i(TAG, "Saving recording to SD card volume: $sdCardVolume")
        MediaStore.Video.Media.getContentUri(sdCardVolume)
      } else {
        Log.i(TAG, "No SD card found or save to internal storage requested, saving to internal storage")
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
      }

      val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Monmon")
        put(MediaStore.Video.Media.IS_PENDING, 1)
      }

      val uri = contentResolver.insert(collectionUri, values)
      currentVideoUri = uri

      return uri?.let {
        contentResolver.openFileDescriptor(it, "w")?.fileDescriptor
      }
    } else {
      // Legacy Android 9 (API 28) and below:
      // getExternalFilesDirs() returns [0] = internal, [1] = removable SD card (if mounted)
      val externalDirs = getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
      val targetDir = externalDirs.firstOrNull { dir ->
        dir != null && Environment.isExternalStorageRemovable(dir) &&
                Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
      } ?: File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
        "Monmon"
      )

      if (!targetDir.exists()) targetDir.mkdirs()
      val videoFile = File(targetDir, fileName)
      currentVideoUri = Uri.fromFile(videoFile)
      return FileOutputStream(videoFile).fd
    }
  }

  private fun findUsbAudioInputDevice(): AudioDeviceInfo? {
    val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)

    return inputDevices.firstOrNull { device ->
      device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
              device.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun getRemovableStorageVolumeName(): String? {
    val volumeNames = MediaStore.getExternalVolumeNames(this)
    return volumeNames.firstOrNull { it != MediaStore.VOLUME_EXTERNAL_PRIMARY }
  }

  private fun startRecording() {
    recorder?.stop()
    recorder?.release()
    recorder = null

    recorder = MediaRecorder()

    recorder?.apply {
      // EVERYTHING HERE IS REQUIRED BEFORE CALLING PREPARE()
      // THIS ISN'T FUCKING DOCUMENTED PROPERLY AND THE EXCEPTION THROWN IS NOT FUCKING HELPFUL
      // FUCK YOU GOOGLE
      setAudioSource(MediaRecorder.AudioSource.MIC)
      setVideoSource(MediaRecorder.VideoSource.SURFACE)
      setInputSurface(recorderSurface)
      setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
      setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
      setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)

      // Must match the resolution of frames drawn to recorderSurface
      if (reduceRes) {
        setVideoSize(1280, 720)
      } else {
        setVideoSize(1920, 1080)
      }

      setVideoFrameRate(30)
      setAudioEncodingBitRate(AUDIO_ENCODING_BITRATE)

      if (highQuality) {
        setVideoEncodingBitRate(VIDEO_BITRATE_HIGH)
      } else {
        setVideoEncodingBitRate(VIDEO_BITRATE)
      }

      setOrientationHint(ORIENTATION_HINT_DEGREES)
      val fd = createVideoOutputFileDescriptor()
        ?: throw IllegalStateException("Failed to create MediaStore FileDescriptor")
      setOutputFile(fd)

      // Route audio input to the UVC/USB device if available (API 28+)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val usbMic = findUsbAudioInputDevice()
        if (usbMic != null) {
          setPreferredDevice(usbMic)
          Log.i(TAG, "Recording audio from USB device: ${usbMic.productName}")
        } else {
          Log.w(TAG, "No USB audio input found, falling back to default mic")
        }
      }

      try {
        prepare()
        start()
        recordingTimer.base = SystemClock.elapsedRealtime()
        recordingTimer.visibility = View.VISIBLE
        recordingTimer.start()
        Log.d("Recording", "Started successfully")
      } catch (e: Exception) {
        Log.e("Recording", "prepare failed: ${e.message}")
      }
    }
  }

  private fun stopRecording() {
    if (!isRecording) {
      return
    }

    try {
      recorder?.stop()

      // Mark recording as complete so it shows up in Gallery/Photos
      currentVideoUri?.let { uri ->
        val values = ContentValues().apply {
          put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        contentResolver.update(uri, values, null, null)
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "MediaRecorder.stop() failed: ${e.message}")
      // Remove empty/corrupt entry on failure
      currentVideoUri?.let { uri ->
        contentResolver.delete(uri, null, null)
      }
    } finally {
      recorder?.reset()
      recorder?.release()
      recorder = null
      currentVideoUri = null
      isRecording = false
      recordingTimer.stop()
      recordingTimer.visibility = View.GONE
      recordingTimer.base = SystemClock.elapsedRealtime()
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    // Init OpenCV
    if (OpenCVLoader.initLocal()) {
      Log.i(TAG, "OpenCV loaded successfully");
    } else {
      Toast.makeText(
        this,
        "OpenCV initialization failed!",
        Toast.LENGTH_LONG
      ).show()
    }

    binding = ActivityFullscreenBinding.inflate(layoutInflater)
    setContentView(binding.root)
    supportActionBar?.setDisplayHomeAsUpEnabled(true)
    val colorInt = ContextCompat.getColor(this, R.color.semitransparent)
    supportActionBar?.setBackgroundDrawable(ColorDrawable(colorInt))
    isFullscreen = true

    imageTools = ImageTools(this)
    recordingTimer = findViewById(R.id.recordingTimer)

    // Set up the user interaction to manually show or hide the system UI.
    fullscreenContent = binding.fullscreenContent
    fullscreenContent.setOnTouchListener { v, event ->
      if (event.pointerCount == 2) {
        panGestureDetector.onTouchEvent(event)
        scaleGestureDetector.onTouchEvent(event)
      }

      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          isPinching = false
        }

        MotionEvent.ACTION_POINTER_DOWN -> {
          // A second finger touched the screen
          isPinching = true
        }

        MotionEvent.ACTION_UP -> {
          // Final check: was a pinch active during this touch sequence?
          // scaleDetector.isInProgress remains true until fingers are lifted
          if (!isPinching && !scaleGestureDetector.isInProgress) {
            toggle()
          }
        }
      }
      true // Consume the event
    }

    fullscreenContentControls = binding.fullscreenContentControls

    supportActionBar
    cameraViewMain = findViewById(R.id.svCameraViewMain)
    cameraViewMain.setAspectRatio(640, 480)
    cameraOverlay = findViewById(R.id.svCameraOverlay)
    scaleGestureDetector = ScaleGestureDetector(
      this,
      ScaleListener(cameraOverlay)
    )
    panGestureDetector = GestureDetector(this, PanListener(cameraOverlay))

    cameraViewMain.getHolder().addCallback(object : SurfaceHolder.Callback {
      override fun surfaceCreated(holder: SurfaceHolder) {
        cameraHelper?.addSurface(holder.getSurface(), false)
      }

      override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
      }

      override fun surfaceDestroyed(holder: SurfaceHolder) {
        cameraHelper?.removeSurface(holder.getSurface())
      }
    })

    binding.recordButton.setOnClickListener {
      if (isRecording){
        binding.recordButton.setText("RECORD")
        stopRecording()
        cameraHelper?.removeSurface(recorderSurface)
        isRecording = false
      } else {
        isRecording = true
        binding.recordButton.setText("STOP")
        startRecording()
        cameraHelper?.addSurface(recorderSurface, true)
      }
    }
  }

  override fun onStart() {
    super.onStart()
    initCameraHelper()
  }

  override fun onStop() {
    super.onStop()
    clearCameraHelper()
  }

  override fun onCreateOptionsMenu(menu: Menu): Boolean {
    menuInflater.inflate(R.menu.menu_view_settings, menu)
    return true
  }

  override fun onOptionsItemSelected(item: MenuItem): Boolean {
    return when (item.itemId) {
      R.id.action_settings -> {
        val dialog = ViewSettingsFragment()
        // 'supportFragmentManager' is available in AppCompatActivity
        dialog.show(supportFragmentManager, "view_settings_dialog")
        true
      }

      else -> super.onOptionsItemSelected(item)
    }
  }

  private fun initCameraHelper() {
    if (!allPermissionsGranted()) {
      requestPermissions()
      return
    }

    if (cameraHelper == null) {
      cameraHelper = CameraHelper()
      cameraHelper?.setStateCallback(stateListener)

      // select a uvc device
      val list: MutableList<UsbDevice?>? = cameraHelper?.getDeviceList()
      if (list != null && list.size > 0) {
        Toast.makeText(
          this,
          "Device: %1s".format(list.get(0)?.deviceName),
          Toast.LENGTH_SHORT
        ).show()
        // Pick the first device
        // TODO: Select from a list
        cameraHelper?.selectDevice(list.get(0))
      } else {
        Toast.makeText(
          this,
          "No usable USB UVC device found! Connect one!",
          Toast.LENGTH_LONG
        ).show()
      }
    }
  }

  private fun clearCameraHelper() {
    cameraHelper?.stopPreview()
    cameraHelper?.release()
    cameraHelper = null
  }

  private fun selectDevice(device: UsbDevice) {
    cameraHelper?.selectDevice(device)
  }

  @Volatile
  private var dontEdge = false

  @Volatile
  private var shouldMerge = true

  @Volatile
  private var color = 0

  @Volatile
  private var threshold = 40

  private val stateListener: ICameraHelper.StateCallback = object : ICameraHelper.StateCallback {
    override fun onAttach(device: UsbDevice) {
      // Called any time a USB UVC device is connected
      selectDevice(device)
    }

    override fun onDeviceOpen(device: UsbDevice?, isFirstOpen: Boolean) {
      cameraHelper?.openCamera()
    }

    override fun onCameraOpen(device: UsbDevice?) {
      //Log.d(TAG, "Sizes:  %s".format(cameraHelper?.supportedSizeList))
      lifecycleScope.launch {
        dataStore.data.collect { prefs ->
          saveToSd = prefs[PreferenceKeys.SAVE_TO_SD] ?: false
          highQuality = prefs[PreferenceKeys.HIGH_QUALITY] ?: false

          val hideRecordButton = prefs[PreferenceKeys.HIDE_RECORD_BUTTON] ?: false
          if (hideRecordButton) {
            binding.recordButton.visibility = View.GONE
          }

          if (cameraHelper?.supportedSizeList == null) {
            Toast.makeText(
              this@FullscreenActivity,
              "Failed to open camera!",
              Toast.LENGTH_SHORT
            ).show()
            return@collect
          }

          reduceRes = prefs[PreferenceKeys.REDUCED_RES] ?: false
          cameraHelper?.stopPreview()

          if (reduceRes) {
            var selectedSize = Size(7, 1280, 720, 30, listOf(30))
            for (size in cameraHelper?.supportedSizeList!!) {
              if (size.height == 720) {
                selectedSize = size
                break
              }
            }
            cameraHelper?.previewSize = selectedSize
          } else {
            // Look for first size closest to 1080p. Ignore fps rating
            // TODO: Add a size selector dropdown
            var selectedSize = Size(7, 1280, 720, 30, listOf(30))
            for (size in cameraHelper?.supportedSizeList!!) {
              if (size.height == 1080) {
                selectedSize = size
                break
              }
            }
            cameraHelper?.previewSize = selectedSize
          }

          cameraHelper?.startPreview()
        }
      }

      cameraHelper?.setFrameCallback(IFrameCallback { frame: ByteBuffer? ->
        lifecycleScope.launch {
          dataStore.data.collect { prefs ->
            shouldMerge =
              prefs[PreferenceKeys.PEAK_VISIBILITY] != PrefsPeakVisiblityType.EDGES_ONLY.ordinal
            dontEdge = prefs[PreferenceKeys.PEAK_VISIBILITY] == PrefsPeakVisiblityType.OFF.ordinal
            color = prefs[PreferenceKeys.PEAK_COLOR] ?: 0
            threshold = prefs[PreferenceKeys.PEAK_THRESHOLD] ?: 40

            val hideRecordButton = prefs[PreferenceKeys.HIDE_RECORD_BUTTON] ?: false
            binding.recordButton.visibility = if (hideRecordButton) View.GONE else View.VISIBLE
          }
        }

        val mappedColor = when (PrefsPeakColorType.entries[color]) {
          PrefsPeakColorType.RED -> Scalar(5.0, 0.0, 0.0)
          PrefsPeakColorType.GREEN -> Scalar(0.0, 5.0, 0.0)
          PrefsPeakColorType.BLUE -> Scalar(0.0, 0.0, 5.0)
          PrefsPeakColorType.YELLOW -> Scalar(5.0, 5.0, 0.0)
          PrefsPeakColorType.WHITE -> Scalar(1.0, 1.0, 1.0)
        }

        val nv21 = ByteArray(frame!!.remaining())
        frame.get(nv21, 0, nv21.size)
        val size: Size? = cameraHelper?.getPreviewSize()

        if (dontEdge) {
          val bmp: Bitmap = imageTools.nv21ToBitmap(nv21, size!!.width, size.height)

          runOnUiThread(Runnable {
            cameraOverlay.setImageBitmap(bmp)
          })
          return@IFrameCallback
        }

        // START PROCESSING FRAME. This could probably be more efficient but requires digging more
        // into OpenCV, which is currently a heap of undocumented trash.

        // Convert from nv21 to something OpenCV can work with
        var yuv = Mat(size!!.height + size.height / 2, size.width, CvType.CV_8UC1)
        yuv.put(0, 0, nv21);
        var rgba = Mat(size.width, size.height, CvType.CV_8UC1)
        Imgproc.cvtColor(yuv, rgba, Imgproc.COLOR_YUV2RGB_NV21, 4);

        val imgGray = Mat()
        val cannyEdges = Mat()
        val colorized = Mat()
        val mergedImage = Mat()

        // Convert source image to grayscale
        Imgproc.cvtColor(rgba, imgGray, Imgproc.COLOR_RGBA2GRAY)

        // Blur source image for easier edge detection
        Imgproc.GaussianBlur(imgGray, imgGray, org.opencv.core.Size(5.0, 5.0), 6.0, 6.0)

        val mappedThreshold = (threshold.toFloat()).map(0.0f, 100.0f, -4.0f, 1.5f)

        // Do teh edging
        Imgproc.Canny(imgGray, cannyEdges, 80.0 * -mappedThreshold, 100.0 * -mappedThreshold)

        // Convert grayscale edges to RGBA colorspace (still gray though)
        Imgproc.cvtColor(cannyEdges, colorized, Imgproc.COLOR_GRAY2RGBA)

        // Colorize edges to overlay on source image
        Core.multiply(colorized, mappedColor, colorized)

        // Thicken lines for better visibility
        val kernel =
          Imgproc.getStructuringElement(Imgproc.MORPH_RECT, org.opencv.core.Size(5.0, 5.0))
        // Apply dilation (iterations=1 for subtle thickening, more for thicker lines)
        Imgproc.dilate(colorized, colorized, kernel, Point(-1.0, -1.0), 1)

        // Merge overlay with source image
        if (shouldMerge) {
          Core.addWeighted(rgba, 1.0, colorized, 0.7, 0.0, mergedImage)
        }

        val finalImage = if (shouldMerge) mergedImage else colorized
        // Convert the OpenCV matrix to a bitmap that Android can use
        val bmp: Bitmap? = imageTools.matToBitmap(finalImage)

        runOnUiThread(Runnable {
          cameraOverlay.setImageBitmap(bmp)
        })
      }, UVCCamera.PIXEL_FORMAT_NV21)
    }

    override fun onCameraClose(device: UsbDevice?) {
      cameraHelper?.stopPreview()
      cameraHelper?.removeSurface(cameraViewMain.getHolder().getSurface())
    }

    override fun onDeviceClose(device: UsbDevice?) {
    }

    override fun onDetach(device: UsbDevice?) {
    }

    override fun onCancel(device: UsbDevice?) {
    }
  }

  override fun onPostCreate(savedInstanceState: Bundle?) {
    super.onPostCreate(savedInstanceState)

    // Trigger the initial hide() shortly after the activity has been
    // created, to briefly hint to the user that UI controls
    // are available.
    delayedHide(100)
  }

  private fun toggle() {
    if (isFullscreen) {
      hide()
    } else {
      show()
    }
  }

  private fun hide() {
    // Hide UI first
    supportActionBar?.hide()
    fullscreenContentControls.visibility = View.GONE
    isFullscreen = false

    // Schedule a runnable to remove the status and navigation bar after a delay
    hideHandler.removeCallbacks(showPart2Runnable)
    hideHandler.postDelayed(hidePart2Runnable, UI_ANIMATION_DELAY.toLong())
  }

  private fun show() {
    // Show the system bar
    if (Build.VERSION.SDK_INT >= 30) {
      fullscreenContent.windowInsetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
    } else {
      fullscreenContent.systemUiVisibility =
        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
          View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
    isFullscreen = true

    // Schedule a runnable to display UI elements after a delay
    hideHandler.removeCallbacks(hidePart2Runnable)
    hideHandler.postDelayed(showPart2Runnable, UI_ANIMATION_DELAY.toLong())
  }

  /**
   * Schedules a call to hide() in [delayMillis], canceling any
   * previously scheduled calls.
   */
  private fun delayedHide(delayMillis: Int) {
    hideHandler.removeCallbacks(hideRunnable)
    hideHandler.postDelayed(hideRunnable, delayMillis.toLong())
  }

  private class ScaleListener(var imageView: ImageView) : SimpleOnScaleGestureListener() {
    private var scaleFactor = 1.0f

    override fun onScale(scaleGestureDetector: ScaleGestureDetector): Boolean {
      scaleFactor *= scaleGestureDetector.getScaleFactor()
      scaleFactor = Math.max(1.0f, Math.min(scaleFactor, 5.0f))
      imageView.setScaleX(scaleFactor)
      imageView.setScaleY(scaleFactor)
      return true
    }
  }

  private class PanListener(var imageView: ImageView) : GestureDetector.SimpleOnGestureListener() {
    override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dX: Float, dY: Float): Boolean {
      // Calculate current scaled boundaries
      val scaledWidth = imageView.width * imageView.scaleX
      val scaledHeight = imageView.height * imageView.scaleY

      // Calculate max pan distance (assuming image is centered initially)
      val maxX = (scaledWidth - imageView.width) / 2f
      val maxY = (scaledHeight - imageView.height) / 2f

      // Apply and clamp the translations
      imageView.translationX = (imageView.translationX - dX).coerceIn(-maxX, maxX)
      imageView.translationY = (imageView.translationY - dY).coerceIn(-maxY, maxY)
      return false
    }
  }

  companion object {
    private const val TAG = "MonMon"

    /**
     * Whether or not the system UI should be auto-hidden after
     * [AUTO_HIDE_DELAY_MILLIS] milliseconds.
     */
    private const val AUTO_HIDE = true

    /**
     * If [AUTO_HIDE] is set, the number of milliseconds to wait after
     * user interaction before hiding the system UI.
     */
    private const val AUTO_HIDE_DELAY_MILLIS = 3000

    /**
     * Some older devices needs a small delay between UI widget updates
     * and a change of the status and navigation bar.
     */
    private const val UI_ANIMATION_DELAY = 300
    private const val VIDEO_BITRATE = 8_000_000
    private const val VIDEO_BITRATE_HIGH = 16_000_000
    private const val AUDIO_ENCODING_BITRATE = 160_000
    private const val ORIENTATION_HINT_DEGREES = 0
  }
}
