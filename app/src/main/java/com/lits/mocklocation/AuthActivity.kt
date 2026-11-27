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
    private var isRegisterMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (SubscriptionManager.isLoggedIn(this)) {
            navigateToMain()
            return
        }

        binding = ActivityAuthBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnTabLogin.setOnClickListener {
            switchAuthTab(false)
        }

        binding.btnTabRegister.setOnClickListener {
            switchAuthTab(true)
        }

        binding.btnServerConfig.setOnClickListener {
            showServerUrlDialog()
        }

        binding.btnSubmitAuth.setOnClickListener {
            submitAuth()
        }

        checkForAppUpdateOnAuth()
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

    private fun switchAuthTab(register: Boolean) {
        isRegisterMode = register
        binding.tvAuthError.visibility = View.GONE

        if (register) {
            binding.btnTabRegister.setBackgroundColor(Color.parseColor("#4F46E5"))
            binding.btnTabRegister.setTextColor(Color.WHITE)
            binding.btnTabLogin.setBackgroundColor(Color.TRANSPARENT)
            binding.btnTabLogin.setTextColor(Color.parseColor("#94A3B8"))

            binding.tilName.visibility = View.VISIBLE
            binding.tilMobile.visibility = View.VISIBLE
            binding.tilIdentifier.hint = "Email Address"
            binding.btnSubmitAuth.text = "START 3-DAY FREE TRIAL"
        } else {
            binding.btnTabLogin.setBackgroundColor(Color.parseColor("#4F46E5"))
            binding.btnTabLogin.setTextColor(Color.WHITE)
            binding.btnTabRegister.setBackgroundColor(Color.TRANSPARENT)
            binding.btnTabRegister.setTextColor(Color.parseColor("#94A3B8"))

            binding.tilName.visibility = View.GONE
            binding.tilMobile.visibility = View.GONE
            binding.tilIdentifier.hint = "Email or Mobile Number"
            binding.btnSubmitAuth.text = "LOGIN TO MOCK GPS"
        }
    }

    private fun submitAuth() {
        binding.tvAuthError.visibility = View.GONE

        val identifier = binding.etIdentifier.text.toString().trim()
        val password = binding.etPassword.text.toString()

        if (isRegisterMode) {
            val name = binding.etName.text.toString().trim()
            val mobile = binding.etMobile.text.toString().trim()
            if (name.isEmpty() || identifier.isEmpty() || mobile.isEmpty() || password.length < 6) {
                showError("Please enter Name, Email, Mobile Number, and a Password (min 6 chars).")
                return
            }

            binding.btnSubmitAuth.isEnabled = false
            binding.btnSubmitAuth.text = "ACTIVATING 3-DAY TRIAL..."
            CoroutineScope(Dispatchers.Main).launch {
                val (ok, msg) = SubscriptionManager.register(this@AuthActivity, name, identifier, mobile, password)
                binding.btnSubmitAuth.isEnabled = true
                binding.btnSubmitAuth.text = "START 3-DAY FREE TRIAL"
                if (ok) {
                    Toast.makeText(this@AuthActivity, msg, Toast.LENGTH_LONG).show()
                    navigateToMain()
                } else {
                    showError(msg)
                }
            }
        } else {
            if (identifier.isEmpty() || password.isEmpty()) {
                showError("Please enter your Email/Mobile and Password.")
                return
            }

            binding.btnSubmitAuth.isEnabled = false
            binding.btnSubmitAuth.text = "VERIFYING ACCOUNT..."
            CoroutineScope(Dispatchers.Main).launch {
                val (ok, msg) = SubscriptionManager.login(this@AuthActivity, identifier, password)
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
            hint = "http://192.168.1.2:8000"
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
