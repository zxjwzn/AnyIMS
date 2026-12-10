package io.github.anyims.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import io.github.anyims.R
import io.github.anyims.databinding.SheetSimProbeBinding
import io.github.anyims.sim.PrivilegedSimProbe
import io.github.anyims.ui.model.ClickDebouncer
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs PrivilegedSimProbe off the main thread on a dedicated serialized executor with
 * sequence-token lifecycle guards so dismissing or rotating mid-probe never leaks or crashes.
 */
class SimProbeBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetSimProbeBinding? = null
    private val binding get() = _binding!!

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncer = ClickDebouncer(600L)
    private val probeSeq = AtomicLong(0L)

    private var isRunning: Boolean = false
    private var lastReport: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetSimProbeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.applyBottomNavInsetsPadding()

        binding.btnProbeClose.setOnClickListener {
            dismissAllowingStateLoss()
        }

        binding.btnProbeCopy.setOnClickListener {
            if (!debouncer.tryAcquire("sim_probe_copy")) return@setOnClickListener
            val text = lastReport
            if (text.isNullOrBlank()) {
                Toast.makeText(requireContext(), R.string.sheet_probe_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val copied = copyToClipboard(requireContext(), "AnyIMS SIM Probe", text)
            val msg = if (copied) getString(R.string.sheet_probe_copied) else "复制失败"
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        binding.btnProbeRerun.setOnClickListener {
            if (isRunning) return@setOnClickListener
            if (!debouncer.tryAcquire("sim_probe_rerun")) return@setOnClickListener
            startProbe()
        }

        val restored = savedInstanceState?.getString(KEY_LAST_REPORT)
        if (!restored.isNullOrBlank()) {
            lastReport = restored
            renderCompleted(restored)
        } else {
            startProbe()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lastReport?.let { outState.putString(KEY_LAST_REPORT, it) }
    }

    override fun onDestroyView() {
        // Invalidate any in-flight background probe callback before releasing view binding
        probeSeq.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        _binding = null
        super.onDestroyView()
    }

    private fun startProbe() {
        val b = _binding ?: return
        val appCtx = requireContext().applicationContext
        val mySeq = probeSeq.incrementAndGet()

        isRunning = true
        b.progressSimProbe.isVisible = true
        b.tvProbeStatus.text = getString(R.string.sheet_probe_running)
        b.tvProbeStatus.setTextColor(
            ContextCompat.getColor(requireContext(), R.color.status_info)
        )
        b.btnProbeCopy.isEnabled = false
        b.btnProbeRerun.isEnabled = false

        UiExecutors.probeExecutor.execute {
            val report = try {
                PrivilegedSimProbe(appCtx).runProbe()
            } catch (t: Throwable) {
                "ERROR: ${t.javaClass.simpleName}: ${t.message}"
            }
            mainHandler.post {
                if (mySeq != probeSeq.get() || !isAdded || _binding == null) return@post
                isRunning = false
                lastReport = report
                renderCompleted(report)
            }
        }
    }

    private fun renderCompleted(report: String) {
        val b = _binding ?: return
        val ctx = context ?: return

        b.progressSimProbe.isVisible = false
        b.tvProbeOutput.text = report.ifBlank { getString(R.string.sheet_probe_empty) }
        b.btnProbeCopy.isEnabled = report.isNotBlank()
        b.btnProbeRerun.isEnabled = true

        val (statusText, colorRes) = when {
            report.contains("Active subscriptions: 0") ->
                "未检测到 SIM 卡" to R.color.status_warning

            report.contains("SecurityException") || report.contains("FAIL ->") || report.contains("ERROR") ->
                "探测异常，请检查特权权限" to R.color.status_error

            report.contains("iccOpenLogicalChannel(ISIM): status=") && report.contains("PASS") ->
                "USIM 鉴权正常" to R.color.status_success

            else ->
                getString(R.string.sheet_probe_done) to R.color.status_success
        }

        b.tvProbeStatus.text = statusText
        b.tvProbeStatus.setTextColor(ContextCompat.getColor(ctx, colorRes))
    }

    companion object {
        const val TAG = "sim_probe_sheet"
        private const val KEY_LAST_REPORT = "key_last_probe_report"

        fun newInstance(): SimProbeBottomSheet = SimProbeBottomSheet()
    }
}
