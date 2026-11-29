package com.lits.mocklocation

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lits.mocklocation.databinding.ActivityAuthBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class AuthActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAuthBinding

    private enum class AuthStep {
        STEP_1_ENTER_MOBILE,
        STEP_2_EXISTING_USER_LOGIN,
        STEP_2_NEW_USER_REGISTER,
        STEP_2_FORGOT_PASSWORD_OTP
    }

    private var currentStep = AuthStep.STEP_1_ENTER_MOBILE
    private var verifiedMobileNumber = ""
    private var existingUserName = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (SubscriptionManager.isLoggedIn(this)) {
            navigateToMain()
            return
        }

        binding = ActivityAuthBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnServerConfig.setOnClickListener {
            showServerUrlDialog()
        }

        binding.btnChangeMobile.setOnClickListener {
            resetToStep1()
        }

        binding.btnForgotPassword.setOnClickListener {
            if (currentStep == AuthStep.STEP_2_EXISTING_USER_LOGIN) {
                triggerForgotPasswordOtpFlow()
            } else if (currentStep == AuthStep.STEP_2_FORGOT_PASSWORD_OTP) {
                showStep2ExistingUser(verifiedMobileNumber, existingUserName)
            }
        }

        binding.btnResendOtp.setOnClickListener {
            val purpose = if (currentStep == AuthStep.STEP_2_FORGOT_PASSWORD_OTP) "reset_password" else "registration"
            requestResendWhatsAppOtp(purpose)
        }

        binding.btnSubmitAuth.setOnClickListener {
            handlePrimaryButtonClick()
        }

        binding.btnAuthWatchTutorial.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://youtu.be/u_ALY_ffpVM")))
            } catch (e: Exception) {
                Toast.makeText(this, "Tutorial URL: https://youtu.be/u_ALY_ffpVM", Toast.LENGTH_LONG).show()
            }
        }

        checkForAppUpdateOnAuth()
    }

    private fun resetToStep1() {
        currentStep = AuthStep.STEP_1_ENTER_MOBILE
        binding.tvAuthError.visibility = View.GONE
        binding.btnChangeMobile.visibility = View.GONE
        binding.layoutOtpRow.visibility = View.GONE
        binding.layoutForgotPasswordRow.visibility = View.GONE

        binding.tvStepStatusBanner.text = "📱 Step 1: Enter your WhatsApp Mobile Number"
        binding.tvStepStatusBanner.setTextColor(Color.parseColor("#38BDF8"))

        binding.etMobile.isEnabled = true
        binding.tilName.visibility = View.GONE
        binding.tilIdentifier.visibility = View.GONE
        binding.tilPassword.visibility = View.GONE
        binding.etPassword.setText("")
        binding.etOtp.setText("")

        binding.btnSubmitAuth.text = "CONTINUE →"
        binding.btnSubmitAuth.backgroundTintList =
            android.content.res.ColorStateList.valueOf(Color.parseColor("#4F46E5"))
        binding.etMobile.requestFocus()
    }

    private fun showStep2ExistingUser(mobile: String, userName: String) {
        currentStep = AuthStep.STEP_2_EXISTING_USER_LOGIN
        verifiedMobileNumber = mobile
        existingUserName = userName
        binding.tvAuthError.visibility = View.GONE
        binding.btnChangeMobile.visibility = View.VISIBLE
        binding.layoutOtpRow.visibility = View.GONE

        val greetingName = userName.takeIf { it.isNotBlank() } ?: mobile
        binding.tvStepStatusBanner.text = "👋 Welcome back, $greetingName!\nEnter your password to login:"
        binding.tvStepStatusBanner.setTextColor(Color.parseColor("#34D399"))

        binding.etMobile.setText(mobile)
        binding.etMobile.isEnabled = false
        binding.tilName.visibility = View.GONE
        binding.tilIdentifier.visibility = View.GONE

        binding.tilPassword.hint = "Enter Your Password"
        binding.tilPassword.visibility = View.VISIBLE
        binding.etPassword.requestFocus()

        binding.layoutForgotPasswordRow.visibility = View.VISIBLE
        binding.btnForgotPassword.text = "💬 Forgot Password? Reset via WhatsApp OTP"

        binding.btnSubmitAuth.text = "LOGIN TO MOCK GPS"
        binding.btnSubmitAuth.backgroundTintList =
            android.content.res.ColorStateList.valueOf(Color.parseColor("#4F46E5"))
    }

    private fun showStep2NewUser(mobile: String, trialDays: Int, otpSent: Boolean) {
        currentStep = AuthStep.STEP_2_NEW_USER_REGISTER
        verifiedMobileNumber = mobile
        binding.tvAuthError.visibility = View.GONE
        binding.btnChangeMobile.visibility = View.VISIBLE
        binding.layoutOtpRow.visibility = View.VISIBLE
        binding.layoutForgotPasswordRow.visibility = View.GONE

        binding.tvStepStatusBanner.text = if (otpSent) {
            "💬 6-Digit OTP sent to your WhatsApp (+91 $mobile)!\nEnter OTP, Name, Email & Password for your $trialDays-Day Free Trial:"
        } else {
            "🎁 New Mobile Number! Tap 'Resend OTP' to receive your WhatsApp code & start your $trialDays-Day Free Trial:"
        }
        binding.tvStepStatusBanner.setTextColor(Color.parseColor("#34D399"))

        binding.etMobile.setText(mobile)
        binding.etMobile.isEnabled = false
        binding.tilName.visibility = View.VISIBLE
        binding.tilIdentifier.visibility = View.VISIBLE

        binding.tilPassword.hint = "Create Password (min 6 chars)"
        binding.tilPassword.visibility = View.VISIBLE
        binding.etOtp.requestFocus()

        binding.btnSubmitAuth.text = "🎁 VERIFY OTP & START $trialDays-DAY FREE TRIAL"
        binding.btnSubmitAuth.backgroundTintList =
            android.content.res.ColorStateList.valueOf(Color.parseColor("#10B981"))
    }

    private fun triggerForgotPasswordOtpFlow() {
        val mobile = verifiedMobileNumber.ifBlank { binding.etMobile.text.toString().trim() }
        if (mobile.isEmpty()) {
            showError("Please enter your mobile number first.")
            return
        }

        binding.btnForgotPassword.isEnabled = false
        binding.btnForgotPassword.text = "⏳ Sending WhatsApp OTP..."
        binding.tvAuthError.visibility = View.GONE

        CoroutineScope(Dispatchers.Main).launch {
            val (ok, msg) = SubscriptionManager.sendWhatsAppOtp(this@AuthActivity, mobile, "reset_password")
            binding.btnForgotPassword.isEnabled = true

            if (ok) {
                currentStep = AuthStep.STEP_2_FORGOT_PASSWORD_OTP
                binding.layoutOtpRow.visibility = View.VISIBLE
                binding.tilName.visibility = View.GONE
                binding.tilIdentifier.visibility = View.GONE
                binding.tilPassword.visibility = View.VISIBLE
                binding.tilPassword.hint = "Enter New Password (min 6 chars)"
                binding.etPassword.setText("")
                binding.etOtp.setText("")
                binding.etOtp.requestFocus()

                binding.tvStepStatusBanner.text =
                    "💬 6-Digit Reset OTP sent to WhatsApp (+91 $mobile)!\nEnter the OTP and your new password below:"
                binding.tvStepStatusBanner.setTextColor(Color.parseColor("#FBBF24"))

                binding.btnForgotPassword.text = "← Back to Password Login"
                binding.btnSubmitAuth.text = "🔑 VERIFY OTP & RESET PASSWORD"
                binding.btnSubmitAuth.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(Color.parseColor("#10B981"))
                Toast.makeText(this@AuthActivity, msg, Toast.LENGTH_LONG).show()
            } else {
                binding.btnForgotPassword.text = "💬 Forgot Password? Reset via WhatsApp OTP"
                showError(msg)
            }
        }
    }

    private fun requestResendWhatsAppOtp(purpose: String) {
        val mobile = verifiedMobileNumber.ifBlank { binding.etMobile.text.toString().trim() }
        if (mobile.isEmpty()) return

        binding.btnResendOtp.isEnabled = false
        binding.btnResendOtp.text = "Sending..."
        binding.tvAuthError.visibility = View.GONE

        CoroutineScope(Dispatchers.Main).launch {
            val (ok, msg) = SubscriptionManager.sendWhatsAppOtp(this@AuthActivity, mobile, purpose)
            binding.btnResendOtp.isEnabled = true
            binding.btnResendOtp.text = "Resend OTP"
            if (ok) {
                Toast.makeText(this@AuthActivity, "✅ $msg", Toast.LENGTH_LONG).show()
            } else {
                showError(msg)
            }
        }
    }

    private fun handlePrimaryButtonClick() {
        binding.tvAuthError.visibility = View.GONE

        when (currentStep) {
            AuthStep.STEP_1_ENTER_MOBILE -> {
                val rawMobile = binding.etMobile.text.toString().trim()
                val digitsOnly = rawMobile.replace(Regex("[^0-9]"), "")
                if (digitsOnly.length < 10) {
                    showError("Please enter a valid 10-digit WhatsApp mobile number.")
                    return
                }

                binding.btnSubmitAuth.isEnabled = false
                binding.btnSubmitAuth.text = "CHECKING MOBILE NUMBER..."
                CoroutineScope(Dispatchers.Main).launch {
                    val result = SubscriptionManager.checkMobileAccount(this@AuthActivity, rawMobile)
                    binding.btnSubmitAuth.isEnabled = true

                    if (!result.ok) {
                        binding.btnSubmitAuth.text = "CONTINUE →"
                        showError(result.message)
                        return@launch
                    }

                    val cleanMobile = result.normalizedMobile.ifBlank { rawMobile }
                    if (result.exists) {
                        showStep2ExistingUser(cleanMobile, result.userName)
                    } else {
                        if (result.otpSent) {
                            Toast.makeText(
                                this@AuthActivity,
                                "💬 6-digit OTP sent to your WhatsApp (+91 $cleanMobile)!",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        showStep2NewUser(cleanMobile, result.trialDays, result.otpSent)
                    }
                }
            }

            AuthStep.STEP_2_EXISTING_USER_LOGIN -> {
                val mobile = verifiedMobileNumber.ifBlank { binding.etMobile.text.toString().trim() }
                val password = binding.etPassword.text.toString()
                if (password.isEmpty()) {
                    showError("Please enter your password (or tap Forgot Password below).")
                    return
                }

                binding.btnSubmitAuth.isEnabled = false
                binding.btnSubmitAuth.text = "LOGGING IN..."
                CoroutineScope(Dispatchers.Main).launch {
                    val (ok, msg) = SubscriptionManager.login(this@AuthActivity, mobile, password)
                    binding.btnSubmitAuth.isEnabled = true
                    binding.btnSubmitAuth.text = "LOGIN TO MOCK GPS"
                    if (ok) {
                        Toast.makeText(this@AuthActivity, msg, Toast.LENGTH_SHORT).show()
                        navigateToMain()
                    } else {
                        showError(msg)
                    }
                }
            }

            AuthStep.STEP_2_NEW_USER_REGISTER -> {
                val mobile = verifiedMobileNumber.ifBlank { binding.etMobile.text.toString().trim() }
                val otp = binding.etOtp.text.toString().trim()
                val name = binding.etName.text.toString().trim()
                val email = binding.etIdentifier.text.toString().trim()
                val password = binding.etPassword.text.toString()

                if (otp.length < 4) {
                    showError("Please enter the 6-digit OTP sent to your WhatsApp.")
                    binding.etOtp.requestFocus()
                    return
                }
                if (name.isEmpty()) {
                    showError("Please enter your Full Name.")
                    binding.etName.requestFocus()
                    return
                }
                if (email.isEmpty() || !email.contains("@")) {
                    showError("Please enter a valid Email ID.")
                    binding.etIdentifier.requestFocus()
                    return
                }
                if (password.length < 6) {
                    showError("Please create a password with at least 6 characters.")
                    binding.etPassword.requestFocus()
                    return
                }

                binding.btnSubmitAuth.isEnabled = false
                binding.btnSubmitAuth.text = "VERIFYING WHATSAPP OTP..."
                CoroutineScope(Dispatchers.Main).launch {
                    val (ok, msg) = SubscriptionManager.register(
                        this@AuthActivity,
                        name,
                        email,
                        mobile,
                        password,
                        otp
                    )
                    binding.btnSubmitAuth.isEnabled = true
                    binding.btnSubmitAuth.text = "🎁 VERIFY OTP & START 3-DAY FREE TRIAL"
                    if (ok) {
                        Toast.makeText(this@AuthActivity, msg, Toast.LENGTH_LONG).show()
                        navigateToMain()
                    } else {
                        showError(msg)
                    }
                }
            }

            AuthStep.STEP_2_FORGOT_PASSWORD_OTP -> {
                val mobile = verifiedMobileNumber.ifBlank { binding.etMobile.text.toString().trim() }
                val otp = binding.etOtp.text.toString().trim()
                val newPassword = binding.etPassword.text.toString()

                if (otp.length < 4) {
                    showError("Please enter the 6-digit OTP sent to your WhatsApp.")
                    binding.etOtp.requestFocus()
                    return
                }
                if (newPassword.length < 6) {
                    showError("Please enter a new password with at least 6 characters.")
                    binding.etPassword.requestFocus()
                    return
                }

                binding.btnSubmitAuth.isEnabled = false
                binding.btnSubmitAuth.text = "VERIFYING OTP & RESETTING PASSWORD..."
                CoroutineScope(Dispatchers.Main).launch {
                    val (ok, msg) = SubscriptionManager.resetPasswordWithOtp(
                        this@AuthActivity,
                        mobile,
                        otp,
                        newPassword
                    )
                    binding.btnSubmitAuth.isEnabled = true
                    binding.btnSubmitAuth.text = "🔑 VERIFY OTP & RESET PASSWORD"
                    if (ok) {
                        Toast.makeText(this@AuthActivity, msg, Toast.LENGTH_LONG).show()
                        navigateToMain()
                    } else {
                        showError(msg)
                    }
                }
            }
        }
    }

    private fun checkForAppUpdateOnAuth() {
        CoroutineScope(Dispatchers.Main).launch {
            val info = SubscriptionManager.checkAppVersion(this@AuthActivity) ?: return@launch
            if (info.isUpdateAvailable) {
                binding.cardAuthUpdateBanner.visibility = View.VISIBLE
                binding.tvAuthUpdateTitle.text = "🚀 Update Available: v${info.latestVersionName}"
                binding.tvAuthUpdateSubtitle.text = if (info.releaseNotes.isNotBlank()) {
                    info.releaseNotes
                } else {
                    "Current: v${BuildConfig.VERSION_NAME} • Tap Update to install v${info.latestVersionName}"
                }
                binding.btnAuthUpdateNow.setOnClickListener {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(info.downloadUrl)))
                    } catch (e: Exception) {
                        Toast.makeText(this@AuthActivity, "Opening download: ${info.downloadUrl}", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                binding.cardAuthUpdateBanner.visibility = View.GONE
            }
        }
    }

    private fun showError(msg: String) {
        binding.tvAuthError.text = msg
        binding.tvAuthError.visibility = View.VISIBLE
    }

    private fun showServerUrlDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etUrl = EditText(this).apply {
            setText(SubscriptionManager.getApiBaseUrl(this@AuthActivity))
            hint = "https://mgps.infoleena.com"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }
        container.addView(etUrl)

        MaterialAlertDialogBuilder(this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog)
            .setTitle("Laravel Webservices URL")
            .setMessage("Enter the base URL of your Laravel webservices server:")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isNotEmpty()) {
                    SubscriptionManager.setApiBaseUrl(this, url)
                    Toast.makeText(this, "Server URL updated to $url", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun navigateToMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
