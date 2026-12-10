package io.github.anyims.ui

import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import io.github.anyims.R
import io.github.anyims.databinding.SheetAboutBinding
import io.github.anyims.ui.model.ClickDebouncer

/**
 * Displays dynamic package version, pure-Root systemless architecture, Emergency Call isolation,
 * and zero-residue uninstall guarantees, plus safe (non-PII) version summary copy.
 */
class AboutBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetAboutBinding? = null
    private val binding get() = _binding!!

    private val debouncer = ClickDebouncer(600L)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetAboutBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.applyBottomNavInsetsPadding()

        val ctx = requireContext()
        val ver = UiPackageInfo.read(ctx)
        val versionLine = getString(R.string.sheet_about_version_format, ver.versionName, ver.versionCode)
        binding.tvAboutVersion.text = "$versionLine · ${ctx.packageName}"

        binding.btnAboutClose.setOnClickListener { dismissAllowingStateLoss() }
        binding.btnAboutDone.setOnClickListener { dismissAllowingStateLoss() }

        binding.btnAboutCopyInfo.setOnClickListener {
            if (!debouncer.tryAcquire("about_copy")) return@setOnClickListener
            val health = UiEnvironmentChecker.inspect(ctx)
            // Deliberately sanitized: never include IMSI, phone numbers, or private IMS IPs
            val summary = buildString {
                appendLine("AnyIMS v${ver.versionName} (Code ${ver.versionCode})")
                appendLine("Package: ${ctx.packageName}")
                appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("Privileged: ${health.isPrivilegedApp} | HiddenAPI: ${health.hiddenApiExempt}")
                append("Architecture: Root Systemless ImsService")
            }
            val copied = copyToClipboard(ctx, "AnyIMS Version Info", summary)
            val msg = if (copied) "已复制" else "复制失败"
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "about_sheet"

        fun newInstance(): AboutBottomSheet = AboutBottomSheet()
    }
}
