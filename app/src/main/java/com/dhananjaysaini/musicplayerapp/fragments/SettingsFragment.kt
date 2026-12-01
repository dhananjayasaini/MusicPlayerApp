package com.dhananjaysaini.musicplayerapp.fragments

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.Fragment
import com.dhananjaysaini.musicplayerapp.R
import com.dhananjaysaini.musicplayerapp.activities.MainActivity
import com.dhananjaysaini.musicplayerapp.activities.SkinThemeActivity
import com.dhananjaysaini.musicplayerapp.constants.Constants
import com.dhananjaysaini.musicplayerapp.databinding.FragmentSettingsBinding
import com.dhananjaysaini.musicplayerapp.repository.ThemeRepository
import com.dhananjaysaini.musicplayerapp.service.MusicService
import com.dhananjaysaini.musicplayerapp.utils.BackgroundPlaybackPermissionHelper
import com.dhananjaysaini.musicplayerapp.utils.EqualizerManager
import com.dhananjaysaini.musicplayerapp.utils.LanguageBottomSheetDialog
import com.dhananjaysaini.musicplayerapp.utils.LocaleHelper
import com.dhananjaysaini.musicplayerapp.utils.SleepTimerBottomSheet
import com.dhananjaysaini.musicplayerapp.utils.ThemeManager
import com.dhananjaysaini.musicplayerapp.utils.HiddenSongManager
import com.dhananjaysaini.musicplayerapp.utils.HiddenMusicBottomSheet
import com.dhananjaysaini.musicplayerapp.viewmodel.MainViewModel
import androidx.lifecycle.ViewModelProvider

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private var equalizerManager: EqualizerManager? = null

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        syncMusicServicePreferences()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupHeader()
        setupProBanner()
        setupGeneralSection()
        setupPlaybackSection()
        setupPreferenceSection()
        setupHelpSection()
    }

    override fun onResume() {
        super.onResume()
        activity?.let { ThemeManager.applyThemeToActivity(it) }
    }

    // -------------------------------------------------------------------------
    // Top Header
    // -------------------------------------------------------------------------
    private fun setupHeader() {
        binding.ivSettingsBack.setOnClickListener {
            val mainActivity = activity as? MainActivity
            if (mainActivity != null) {
                mainActivity.findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(
                    R.id.bottomNavigation
                )?.selectedItemId = R.id.nav_home
            } else {
                activity?.onBackPressedDispatcher?.onBackPressed()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Pro Banner Card
    // -------------------------------------------------------------------------
    private fun setupProBanner() {
        binding.cardProBanner.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(getString(R.string.pro_dialog_title))
                .setMessage(getString(R.string.pro_dialog_msg))
                .setPositiveButton(getString(R.string.pro_dialog_btn_upgrade)) { _, _ ->
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.pro_iap_coming_soon),
                        Toast.LENGTH_LONG
                    ).show()
                }
                .setNegativeButton(getString(R.string.pro_dialog_btn_later), null)
                .show()
        }
    }

    // -------------------------------------------------------------------------
    // Section 1: General
    // -------------------------------------------------------------------------
    private fun setupGeneralSection() {
        val sharedPref = requireContext().getSharedPreferences("app_settings", Context.MODE_PRIVATE)

        // 1. Hidden music
        binding.rowHiddenMusic.setOnClickListener {
            showHiddenMusicDialog()
        }

        // 2. Music transfer
        binding.rowMusicTransfer.setOnClickListener {
            showMusicTransferDialog()
        }

        // 3. Color Themes & Accent
        binding.btnSettingTheme.setOnClickListener {
            startActivity(Intent(requireContext(), SkinThemeActivity::class.java))
        }

        // 4. Dark Mode
/*        binding.rowDarkMode.visibility = View.GONE
        val isDark = ThemeManager.isDarkTheme(requireContext())
        binding.switchDarkMode.isChecked = isDark
        binding.tvDarkModeStatus.text = if (isDark) getString(R.string.status_on) else getString(R.string.status_off)

        binding.switchDarkMode.setOnCheckedChangeListener { _, isChecked ->
            binding.tvDarkModeStatus.text = if (isChecked) getString(R.string.status_on) else getString(R.string.status_off)

            if (isChecked) {
                val currentTheme = ThemeManager.getCurrentTheme(requireContext())
                val darkTheme = if (currentTheme.isDark) {
                    currentTheme
                } else {
                    ThemeRepository.findThemeById("color_2")
                        ?: ThemeRepository.getColorThemes().firstOrNull { it.isDark }
                        ?: currentTheme
                }
                ThemeManager.saveTheme(requireContext(), darkTheme)
            } else {
                val lightTheme = ThemeRepository.findThemeById("color_6")
                    ?: ThemeRepository.getColorThemes().firstOrNull { !it.isDark }
                    ?: ThemeManager.getCurrentTheme(requireContext())
                ThemeManager.saveTheme(requireContext(), lightTheme)
            }
            requireActivity().recreate()
        }*/

        // 5. Equalizer & Bass Boost
        equalizerManager = EqualizerManager(requireContext())
        binding.btnSettingEqualizer.setOnClickListener {
            val sessionId = MusicService.mediaPlayer?.audioSessionId ?: -1
            if (sessionId > 0) {
                equalizerManager?.showEqualizer(sessionId)
            } else {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.play_song_first_eq),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        // 6. Sleep Timer
        binding.btnSettingSleepTimer.setOnClickListener {
            val bottomSheet = SleepTimerBottomSheet()
            bottomSheet.show(parentFragmentManager, "SleepTimerBottomSheet")
        }
    }

    // -------------------------------------------------------------------------
    // Section 2: Playback
    // -------------------------------------------------------------------------
    private fun setupPlaybackSection() {
        val sharedPref = requireContext().getSharedPreferences("app_settings", Context.MODE_PRIVATE)

        // 1. Simultaneous playback
        val simultaneous = sharedPref.getBoolean("simultaneous_playback", false)
        binding.switchSimultaneous.isChecked = simultaneous
        binding.switchSimultaneous.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("simultaneous_playback", isChecked).apply()
            syncMusicServicePlaybackPreferences()
            val msg = if (isChecked) getString(R.string.toast_simultaneous_enabled) else getString(R.string.toast_simultaneous_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        // 2. Crossfade
        val crossfade = sharedPref.getBoolean("crossfade_playback", false)
        binding.switchCrossfade.isChecked = crossfade
        binding.switchCrossfade.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("crossfade_playback", isChecked).apply()
            syncMusicServicePlaybackPreferences()
            val msg = if (isChecked) getString(R.string.toast_crossfade_enabled) else getString(R.string.toast_crossfade_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        // 3. Gapless playback
        val gapless = sharedPref.getBoolean("gapless_playback", false)
        binding.switchGapless.isChecked = gapless
        binding.switchGapless.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("gapless_playback", isChecked).apply()
            val msg = if (isChecked) getString(R.string.toast_gapless_enabled) else getString(R.string.toast_gapless_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        // 4. Pause on detach (default true)
        val pauseOnDetach = sharedPref.getBoolean("pause_on_detach", true)
        binding.switchPauseDetach.isChecked = pauseOnDetach
        binding.switchPauseDetach.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("pause_on_detach", isChecked).apply()
            syncMusicServicePlaybackPreferences()
            val msg = if (isChecked) getString(R.string.toast_pause_detach_enabled) else getString(R.string.toast_pause_detach_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }
    }

    // -------------------------------------------------------------------------
    // Section 3: Preference
    // -------------------------------------------------------------------------
    private fun setupPreferenceSection() {
        val sharedPref = requireContext().getSharedPreferences("app_settings", Context.MODE_PRIVATE)

        // 1. Keep screen on (default false)
        val keepScreenOn = sharedPref.getBoolean("keep_screen_on", false)
        binding.switchKeepScreenOn.isChecked = keepScreenOn
        binding.switchKeepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("keep_screen_on", isChecked).apply()
            val msg = if (isChecked) getString(R.string.toast_screen_on_enabled) else getString(R.string.toast_screen_on_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        // 2. Lock screen playing (default true)
        val lockScreen = sharedPref.getBoolean("lock_screen_playing", true)
        binding.switchLockScreen.isChecked = lockScreen
        binding.switchLockScreen.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("lock_screen_playing", isChecked).apply()
            syncMusicServicePreferences()
            val msg = if (isChecked) getString(R.string.toast_lock_screen_enabled) else getString(R.string.toast_lock_screen_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
        }

        // 3. Notifications (default true)
        val notifications = sharedPref.getBoolean("notifications_enabled", true)
        binding.switchNotifications.isChecked = notifications
        binding.switchNotifications.setOnCheckedChangeListener { _, isChecked ->
            sharedPref.edit().putBoolean("notifications_enabled", isChecked).apply()
            val msg = if (isChecked) getString(R.string.toast_notifications_enabled) else getString(R.string.toast_notifications_disabled)
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()

            if (isChecked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !BackgroundPlaybackPermissionHelper.isPermissionGranted(requireContext())
            ) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                syncMusicServicePreferences()
            }
        }

        // 4. Language
        val currentLang = LocaleHelper.getCurrentLanguage(requireContext())
        binding.tvCurrentLanguage.text = if (currentLang.nativeName.equals(currentLang.englishName, ignoreCase = true)) {
            currentLang.nativeName
        } else {
            "${currentLang.nativeName} (${currentLang.englishName})"
        }
        binding.rowLanguage.setOnClickListener {
            LanguageBottomSheetDialog.newInstance { selectedLang ->
                binding.tvCurrentLanguage.text = if (selectedLang.nativeName.equals(selectedLang.englishName, ignoreCase = true)) {
                    selectedLang.nativeName
                } else {
                    "${selectedLang.nativeName} (${selectedLang.englishName})"
                }
            }.show(parentFragmentManager, LanguageBottomSheetDialog.TAG)
        }
    }

    // -------------------------------------------------------------------------
    // Section 4: Help
    // -------------------------------------------------------------------------
    private fun setupHelpSection() {
        // 1. FAQ
        binding.rowFaq.setOnClickListener {
            showFaqDialog()
        }

        // 2. Feedback
        binding.btnSettingFeedback.setOnClickListener {
            sendFeedback(requireContext())
        }

        // 3. Rate us
        binding.rowRateUs.setOnClickListener {
            rateApp()
        }

        // 4. Manage subscription
        binding.rowManageSubscription.setOnClickListener {
            showManageSubscriptionDialog()
        }

        // 5. Privacy policy
        binding.rowPrivacyPolicy.setOnClickListener {
            showPrivacyPolicyDialog()
        }

        // 6. Terms of use
        binding.rowTermsOfUse.setOnClickListener {
            showTermsOfUseDialog()
        }

        // 7. Version & About
        val appVersion = getAppVersion(requireContext())
        binding.tvAppVersion.text = "4.5.0.190" // matches screenshot aesthetic
        binding.tvVersionTag.text = "v$appVersion"

        binding.btnSettingAbout.setOnClickListener {
            val aboutMessage = buildBoldPointsMessage(
                intro = null,
                points = listOf(
                    getString(R.string.about_app_heading) to "",
                    getString(R.string.about_version_label) to " 4.5.0.190 (Build $appVersion)"
                ),
                separator = "",
                betweenItems = "\n",
                footer = "\n\n" + getString(R.string.about_footer_text)
            )
            showWhiteAboutDialog(
                title = getString(R.string.about_dialog_title),
                message = aboutMessage,
                positiveText = getString(R.string.btn_ok)
            )
        }
    }

    // -------------------------------------------------------------------------
    // Dialog Helpers
    // -------------------------------------------------------------------------

    private fun showHiddenMusicDialog() {
        HiddenMusicBottomSheet().show(parentFragmentManager, "HiddenMusicBottomSheet")
    }

    private fun showMusicTransferDialog() {
        val transferOptions = arrayOf(
            "Transfer via Wi-Fi Direct",
            "Nearby Share / Quick Share",
            "Export Playlists & Library Info",
            "Import Music Backup"
        )
        AlertDialog.Builder(requireContext())
            .setTitle("Music Transfer 📲")
            .setItems(transferOptions) { _, which ->
                when (which) {
                    0, 1 -> {
                        Toast.makeText(
                            requireContext(),
                            "Searching for nearby devices on the local network...",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    2 -> {
                        Toast.makeText(
                            requireContext(),
                            "Exporting playlist data to internal storage...",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> {
                        Toast.makeText(
                            requireContext(),
                            "Select a backup file to import...",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    private fun showFaqDialog() {
        val faqItems = listOf(
            getString(R.string.faq_q1) to getString(R.string.faq_a1),
            getString(R.string.faq_q2) to getString(R.string.faq_a2),
            getString(R.string.faq_q3) to getString(R.string.faq_a3),
            getString(R.string.faq_q4) to getString(R.string.faq_a4),
            getString(R.string.faq_q5) to getString(R.string.faq_a5)
        )

        showWhiteAboutDialog(
            title = getString(R.string.faq_dialog_title),
            message = buildBoldPointsMessage(intro = null, points = faqItems, separator = "\n"),
            positiveText = getString(R.string.btn_got_it)
        )
    }

    private fun rateApp() {
        val packageName = requireContext().packageName
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=$packageName")
                )
            )
        } catch (_: Exception) {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
                )
            )
        }
    }

    private fun showManageSubscriptionDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.sub_dialog_title))
            .setMessage(getString(R.string.sub_dialog_msg))
            .setPositiveButton(getString(R.string.sub_dialog_btn_upgrade)) { _, _ ->
                Toast.makeText(
                    requireContext(),
                    getString(R.string.sub_iap_active_toast),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(getString(R.string.close), null)
            .show()
    }

    private fun showPrivacyPolicyDialog() {
        val points = listOf(
            getString(R.string.privacy_p1_title) to (" " + getString(R.string.privacy_p1_body)),
            getString(R.string.privacy_p2_title) to (" " + getString(R.string.privacy_p2_body)),
            getString(R.string.privacy_p3_title) to (" " + getString(R.string.privacy_p3_body)),
            getString(R.string.privacy_p4_title) to (" " + getString(R.string.privacy_p4_body)),
            getString(R.string.privacy_p5_title) to (" " + getString(R.string.privacy_p5_body))
        )
        showWhiteAboutDialog(
            title = getString(R.string.privacy_dialog_title),
            message = buildBoldPointsMessage(
                intro = getString(R.string.privacy_dialog_intro),
                points = points,
                separator = ""
            ),
            positiveText = getString(R.string.btn_understand)
        )
    }

    private fun showTermsOfUseDialog() {
        val points = listOf(
            getString(R.string.terms_p1_title) to (" " + getString(R.string.terms_p1_body)),
            getString(R.string.terms_p2_title) to (" " + getString(R.string.terms_p2_body)),
            getString(R.string.terms_p3_title) to (" " + getString(R.string.terms_p3_body))
        )
        showWhiteAboutDialog(
            title = getString(R.string.terms_dialog_title),
            message = buildBoldPointsMessage(
                intro = getString(R.string.terms_dialog_intro),
                points = points,
                separator = ""
            ),
            positiveText = getString(R.string.btn_accept)
        )
    }

    private fun buildBoldPointsMessage(
        intro: String?,
        points: List<Pair<String, String>>,
        separator: String = "\n",
        betweenItems: String = "\n\n",
        footer: String? = null
    ): CharSequence {
        val builder = SpannableStringBuilder()
        if (!intro.isNullOrEmpty()) {
            builder.append(intro).append("\n\n")
        }
        points.forEachIndexed { index, (lead, body) ->
            val start = builder.length
            builder.append(lead)
            builder.setSpan(
                StyleSpan(Typeface.BOLD),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (body.isNotEmpty()) {
                builder.append(separator).append(body)
            }
            if (index < points.lastIndex) {
                builder.append(betweenItems)
            }
        }
        if (!footer.isNullOrEmpty()) {
            builder.append(footer)
        }
        return builder
    }

    private fun showWhiteAboutDialog(title: String, message: CharSequence, positiveText: String) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_about_white, null)
        dialogView.findViewById<TextView>(R.id.tvDialogTitle).text = title
        dialogView.findViewById<TextView>(R.id.tvDialogMessage).text = message
        val btnPositive = dialogView.findViewById<TextView>(R.id.btnDialogPositive)
        btnPositive.text = positiveText

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        btnPositive.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun sendFeedback(context: Context) {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            putExtra(Intent.EXTRA_EMAIL, arrayOf("support@musicplayer.com"))
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.feedback_email_subject))
            putExtra(
                Intent.EXTRA_TEXT,
                context.getString(R.string.feedback_body_prefix) + "\n\n" +
                        "---- Device Info ----\n" +
                        "Device: ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                        "Android Version: ${Build.VERSION.RELEASE}\n" +
                        "App Version: ${getAppVersion(context)}\n"
            )
        }

        try {
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.send_feedback_title)))
        } catch (_: Exception) {
            Toast.makeText(context, context.getString(R.string.toast_no_email_app), Toast.LENGTH_SHORT).show()
        }
    }

    private fun getAppVersion(context: Context): String {
        return try {
            val versionInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            versionInfo.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    private fun syncMusicServicePreferences() {
        sendMusicServiceSyncAction(Constants.ACTION_REFRESH_NOTIFICATION)
    }

    private fun syncMusicServicePlaybackPreferences() {
        sendMusicServiceSyncAction(Constants.ACTION_REFRESH_PLAYBACK_PREFS)
    }

    private fun sendMusicServiceSyncAction(actionName: String) {
        val ctx = context ?: return
        if (MusicService.song != null || MusicService.mediaPlayer != null) {
            try {
                ctx.startService(
                    Intent(ctx, MusicService::class.java).apply {
                        action = actionName
                    }
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        equalizerManager?.release()
        _binding = null
    }
}
