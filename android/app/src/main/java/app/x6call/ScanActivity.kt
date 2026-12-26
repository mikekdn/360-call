package app.x6call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reads a hosting phone's QR code: a square camera view, with two controls under it, one to read
 * the code from a picture on the phone instead (a screenshot someone sent, say) and one for the
 * camera's light. The text of the code comes back as the result's [EXTRA_TEXT].
 */
class ScanActivity : AppCompatActivity() {

    private lateinit var camera: BarcodeView
    private lateinit var lightButton: ImageButton
    private var lightOn = false
    private var cameraAllowed = false

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraAllowed = granted
        if (granted) camera.resume()
        else Toast.makeText(this, R.string.scan_no_camera, Toast.LENGTH_LONG).show()
    }

    private val pickPicture = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) readPicture(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val fill = ViewGroup.LayoutParams.MATCH_PARENT

        fun roundButton(icon: Int, label: Int, onPress: () -> Unit) = ImageButton(this).apply {
            setBackgroundResource(R.drawable.round_button)
            setImageResource(icon)
            contentDescription = getString(label)
            backgroundTintList = ColorStateList.valueOf(Color.argb(0x66, 0xFF, 0xFF, 0xFF))
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setOnClickListener { onPress() }
        }

        val root = FrameLayout(this).apply { setBackgroundResource(R.drawable.waiting_background) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val prompt = TextView(this).apply {
            text = getString(R.string.direct_scan_prompt)
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
        }
        // A square, as wide as the shorter side of the screen allows.
        val screen = resources.displayMetrics
        val side = (minOf(screen.widthPixels, screen.heightPixels) - dp(64)).coerceAtMost(dp(360))
        camera = BarcodeView(this).apply {
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            decodeSingle { result -> finishWith(result.text) }
        }
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val pictureButton = roundButton(R.drawable.ic_picture, R.string.scan_picture) { pickPicture.launch("image/*") }
        lightButton = roundButton(R.drawable.ic_flashlight, R.string.scan_light) { toggleLight() }
        // A phone with no camera light gets no button for one.
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) lightButton.visibility = android.view.View.GONE
        for (button in listOf(pictureButton, lightButton)) {
            controls.addView(button, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginStart = dp(12); marginEnd = dp(12) })
        }
        column.addView(prompt, LinearLayout.LayoutParams(wrap, wrap).apply { bottomMargin = dp(20) })
        column.addView(camera, LinearLayout.LayoutParams(side, side))
        column.addView(controls, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(24) })
        root.addView(column, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))

        val back = roundButton(R.drawable.ic_back, R.string.scan_close) { finish() }
        root.addView(back, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.START).apply {
            topMargin = dp(40)
            marginStart = dp(12)
        })
        setContentView(root)

        // Android asks the user for the camera the first time; a picture can be read without it.
        cameraAllowed = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!cameraAllowed) askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun toggleLight() {
        if (!cameraAllowed) return
        lightOn = !lightOn
        camera.setTorch(lightOn)
        lightButton.backgroundTintList = ColorStateList.valueOf(if (lightOn) Color.WHITE else Color.argb(0x66, 0xFF, 0xFF, 0xFF))
        lightButton.imageTintList = ColorStateList.valueOf(if (lightOn) Color.BLACK else Color.WHITE)
    }

    /** Looks for a QR code in a picture chosen from the phone. */
    private fun readPicture(uri: Uri) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    // Read at a size a code is still clear at, without holding a huge picture.
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    var shrink = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / shrink > 2000) shrink *= 2
                    val picture = contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = shrink })
                    } ?: return@runCatching null
                    val pixels = IntArray(picture.width * picture.height)
                    picture.getPixels(pixels, 0, picture.width, 0, 0, picture.width, picture.height)
                    val source = RGBLuminanceSource(picture.width, picture.height, pixels)
                    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text
                }.getOrNull()
            }
            if (text != null) finishWith(text)
            else Toast.makeText(this@ScanActivity, R.string.scan_no_code, Toast.LENGTH_LONG).show()
        }
    }

    private fun finishWith(text: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (cameraAllowed) camera.resume()
    }

    override fun onPause() {
        camera.pause()
        super.onPause()
    }

    companion object {
        const val EXTRA_TEXT = "text"
    }
}
