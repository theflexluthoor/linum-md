package app.linum.android

import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.linum.android.databinding.ActivityMainBinding
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.DocumentMode
import app.linum.core.nativebridge.LinumNativeBridge

/**
 * Root shell activity hosting the Linum MD workspace, reader, and editor surfaces.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentMode: DocumentMode = DocumentMode.READ

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        currentMode = savedInstanceState
            ?.getString(KEY_DOCUMENT_MODE)
            ?.let { name -> DocumentMode.entries.firstOrNull { it.name == name } }
            ?: DocumentMode.READ

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        renderEngineHandshake()
        setupModePill()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DOCUMENT_MODE, currentMode.name)
    }

    private fun applyEdgeToEdgeInsets() {
        val topBarInitialLeft = binding.topBar.paddingLeft
        val topBarInitialTop = binding.topBar.paddingTop
        val topBarInitialRight = binding.topBar.paddingRight

        val docInitialLeft = binding.documentContainer.paddingLeft
        val docInitialRight = binding.documentContainer.paddingRight
        val docInitialBottom = binding.documentContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val safeInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.updatePadding(
                left = topBarInitialLeft + safeInsets.left,
                top = topBarInitialTop + safeInsets.top,
                right = topBarInitialRight + safeInsets.right
            )
            binding.documentContainer.updatePadding(
                left = docInitialLeft + safeInsets.left,
                right = docInitialRight + safeInsets.right,
                bottom = docInitialBottom + safeInsets.bottom
            )
            insets
        }
    }

    private fun renderEngineHandshake() {
        val sample = getString(R.string.bootstrap_sample_markdown)
        binding.engineStatusText.text = try {
            val version = LinumNativeBridge.engineVersion()
            val summary = LinumNativeBridge.summarizeDocument(sample)
            val lineCount = LinumNativeBridge.openSession(sample).use { session ->
                session.status().lineCount
            }
            getString(
                R.string.engine_status_template,
                version,
                lineCount,
                summary.blockCount
            )
        } catch (_: UnsatisfiedLinkError) {
            getString(R.string.engine_load_error)
        }
    }

    private fun setupModePill() {
        updateModeUi(animate = false)
        binding.modeToggleButton.setOnClickListener { button ->
            button.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            currentMode = if (currentMode == DocumentMode.READ) {
                DocumentMode.EDIT
            } else {
                DocumentMode.READ
            }
            updateModeUi(animate = true)
        }
    }

    private fun updateModeUi(animate: Boolean) {
        val targetLabel = when (currentMode) {
            DocumentMode.READ -> getString(R.string.mode_read)
            DocumentMode.EDIT -> getString(R.string.mode_edit)
        }
        val targetHint = when (currentMode) {
            DocumentMode.READ -> getString(R.string.mode_read_hint)
            DocumentMode.EDIT -> getString(R.string.mode_edit_hint)
        }

        binding.modeToggleButton.text = targetLabel
        binding.modeHintText.animate().cancel()
        if (animate) {
            binding.modeHintText.animate()
                .alpha(0f)
                .setDuration(LinumTokens.MODE_SWITCH_DURATION_MS / 2)
                .withEndAction {
                    binding.modeHintText.text = targetHint
                    binding.modeHintText.animate()
                        .alpha(1f)
                        .setDuration(LinumTokens.MODE_SWITCH_DURATION_MS / 2)
                        .start()
                }
                .start()
        } else {
            binding.modeHintText.alpha = 1f
            binding.modeHintText.text = targetHint
        }
    }

    companion object {
        private const val KEY_DOCUMENT_MODE: String = "linum.document_mode"
    }
}
