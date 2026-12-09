package com.wdr.readestx6d.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.wdr.readestx6d.R
import com.wdr.readestx6d.ReadestApp
import com.wdr.readestx6d.data.PreferencesStore
import com.wdr.readestx6d.databinding.ActivityAuthSyncBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AuthSyncActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAuthSyncBinding
    private val prefs by lazy { ReadestApp.instance.prefs }
    private val syncManager by lazy { ReadestApp.instance.syncManager }

    private var devicePollJob: Job? = null
    private var advancedExpanded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAuthSyncBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        setupAuthTabs()
        setupAccountControls()
        setupAdvancedServerSection()
        setupKosyncSection()
        refreshAccountUi()
    }

    private fun setupAuthTabs() {
        fun showPanel(which: Int) {
            binding.panelPassword.visibility = if (which == 0) View.VISIBLE else View.GONE
            binding.panelOtp.visibility = if (which == 1) View.VISIBLE else View.GONE
            binding.panelDevice.visibility = if (which == 2) View.VISIBLE else View.GONE
        }
        binding.btnTabPassword.setOnClickListener { showPanel(0) }
        binding.btnTabOtp.setOnClickListener { showPanel(1) }
        binding.btnTabDevice.setOnClickListener { showPanel(2) }
        showPanel(0)

        // 1. Email + Password login
        binding.btnLoginPassword.setOnClickListener {
            val email = binding.etEmail.text?.toString()?.trim().orEmpty()
            val password = binding.etPassword.text?.toString().orEmpty()
            if (email.isEmpty() || password.isEmpty()) {
                Toast.makeText(this, "请输入邮箱和密码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            setStatus("正在登录 Readest 云端…")
            lifecycleScope.launch {
                val res = syncManager.signInWithPassword(email, password)
                if (res.isSuccess) {
                    onSignedInSuccess(res.getOrNull() ?: email)
                } else {
                    setStatus("登录失败：${res.exceptionOrNull()?.message ?: "请检查账号密码或网络"}")
                }
            }
        }

        // 2. Email OTP login
        binding.btnSendOtp.setOnClickListener {
            val email = binding.etOtpEmail.text?.toString()?.trim().orEmpty()
            if (email.isEmpty()) {
                Toast.makeText(this, "请先输入邮箱地址", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            setStatus("正在发送验证码到 $email …")
            lifecycleScope.launch {
                val res = syncManager.sendEmailOtp(email)
                if (res.isSuccess) {
                    setStatus("验证码已发送，请查收邮件后输入 6 位验证码")
                } else {
                    setStatus("发送验证码失败：${res.exceptionOrNull()?.message ?: "网络错误"}")
                }
            }
        }

        binding.btnVerifyOtp.setOnClickListener {
            val email = binding.etOtpEmail.text?.toString()?.trim().orEmpty()
            val code = binding.etOtpCode.text?.toString()?.trim().orEmpty()
            if (email.isEmpty() || code.isEmpty()) {
                Toast.makeText(this, "请输入邮箱和验证码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            setStatus("正在校验验证码…")
            lifecycleScope.launch {
                val res = syncManager.verifyEmailOtp(email, code)
                if (res.isSuccess) {
                    onSignedInSuccess(res.getOrNull() ?: email)
                } else {
                    setStatus("验证失败：${res.exceptionOrNull()?.message ?: "验证码无效或已过期"}")
                }
            }
        }

        // 3. Device Code login
        binding.btnRequestDeviceCode.setOnClickListener {
            devicePollJob?.cancel()
            setStatus("正在向 Readest 服务器申请设备授权码…")
            lifecycleScope.launch {
                val res = syncManager.requestDeviceCode()
                val info = res.getOrNull()
                if (info == null) {
                    setStatus("获取设备码失败：${res.exceptionOrNull()?.message ?: "网络错误"}")
                    return@launch
                }
                binding.tvDeviceCode.visibility = View.VISIBLE
                binding.tvDeviceCode.text = info.userCode
                binding.tvDeviceUrl.visibility = View.VISIBLE
                val urlText = info.verificationUriComplete?.takeIf { it.isNotBlank() } ?: info.verificationUri
                binding.tvDeviceUrl.text = "请在手机/电脑浏览器打开以下链接并确认授权：\n$urlText"
                setStatus("等待浏览器确认授权中（自动轮询）…")

                startDeviceCodePolling(info.deviceCode, info.interval.coerceAtLeast(3), info.expiresIn.coerceAtLeast(60))
            }
        }
    }

    private fun startDeviceCodePolling(deviceCode: String, intervalSec: Int, expiresInSec: Int) {
        devicePollJob?.cancel()
        devicePollJob = lifecycleScope.launch {
            val deadline = System.currentTimeMillis() + expiresInSec * 1000L
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(intervalSec * 1000L)
                val poll = syncManager.pollDeviceToken(deviceCode)
                if (poll.isSuccess) {
                    val signedInEmail = poll.getOrNull()
                    if (!signedInEmail.isNullOrBlank()) {
                        onSignedInSuccess(signedInEmail)
                        return@launch
                    }
                } else {
                    setStatus("授权轮询异常：${poll.exceptionOrNull()?.message ?: "重试中…"}")
                }
            }
            setStatus("设备授权码已过期，请重新点击获取")
        }
    }

    private fun setupAccountControls() {
        binding.switchAutoSync.isChecked = prefs.autoSyncOnOpen
        binding.switchAutoSync.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoSyncOnOpen = isChecked
        }

        binding.switchAutoUpload.isChecked = prefs.uploadBooksToCloud
        binding.switchAutoUpload.setOnCheckedChangeListener { _, isChecked ->
            prefs.uploadBooksToCloud = isChecked
        }

        binding.btnSyncAll.setOnClickListener {
            runFullSync()
        }

        binding.btnSignOut.setOnClickListener {
            devicePollJob?.cancel()
            lifecycleScope.launch {
                syncManager.signOut()
                refreshAccountUi()
                setStatus("已退出 Readest 云端账号")
            }
        }
    }

    private fun setupAdvancedServerSection() {
        binding.etApiBaseUrl.setText(prefs.apiBaseUrl)
        binding.etSupabaseUrl.setText(prefs.supabaseUrl)

        binding.tvToggleAdvanced.setOnClickListener {
            advancedExpanded = !advancedExpanded
            binding.panelAdvanced.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            binding.tvToggleAdvanced.text = if (advancedExpanded) {
                "▾ 高级服务器设置（自建 Readest 实例）"
            } else {
                "▸ 高级服务器设置（自建 Readest 实例）"
            }
        }

        binding.btnSaveServer.setOnClickListener {
            val api = binding.etApiBaseUrl.text?.toString()?.trim().orEmpty()
            val supa = binding.etSupabaseUrl.text?.toString()?.trim().orEmpty()
            if (api.startsWith("http")) prefs.apiBaseUrl = api
            if (supa.startsWith("http")) prefs.supabaseUrl = supa
            Toast.makeText(this, "服务器地址已保存", Toast.LENGTH_SHORT).show()
        }

        binding.btnResetServer.setOnClickListener {
            prefs.apiBaseUrl = PreferencesStore.DEFAULT_API_BASE_URL
            prefs.supabaseUrl = PreferencesStore.DEFAULT_SUPABASE_URL
            prefs.supabaseAnonKey = PreferencesStore.DEFAULT_SUPABASE_ANON_KEY
            binding.etApiBaseUrl.setText(prefs.apiBaseUrl)
            binding.etSupabaseUrl.setText(prefs.supabaseUrl)
            Toast.makeText(this, "已恢复 Readest 官方云服务默认地址", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupKosyncSection() {
        binding.switchKosync.isChecked = prefs.kosyncEnabled
        binding.etKosyncUrl.setText(prefs.kosyncServerUrl)
        binding.etKosyncUser.setText(prefs.kosyncUsername)

        binding.switchKosync.setOnCheckedChangeListener { _, isChecked ->
            prefs.kosyncEnabled = isChecked
        }

        binding.btnSaveKosync.setOnClickListener {
            saveKosyncFields()
            Toast.makeText(this, "KOSync 配置已保存", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestKosync.setOnClickListener {
            saveKosyncFields()
            setStatus("正在测试 KOSync 连接…")
            lifecycleScope.launch {
                val res = syncManager.testKoSync()
                if (res.isSuccess) {
                    setStatus("KOSync 连接测试成功！")
                } else {
                    setStatus("KOSync 连接失败：${res.exceptionOrNull()?.message ?: "请检查服务器与账号"}")
                }
            }
        }
    }

    private fun saveKosyncFields() {
        prefs.kosyncEnabled = binding.switchKosync.isChecked
        val url = binding.etKosyncUrl.text?.toString()?.trim().orEmpty()
        if (url.isNotEmpty()) prefs.kosyncServerUrl = url
        prefs.kosyncUsername = binding.etKosyncUser.text?.toString()?.trim().orEmpty()
        val rawPass = binding.etKosyncPassword.text?.toString().orEmpty()
        if (rawPass.isNotEmpty()) {
            prefs.kosyncPasswordMd5 = md5Hex(rawPass)
            binding.etKosyncPassword.setText("")
        }
    }

    private fun onSignedInSuccess(email: String) {
        devicePollJob?.cancel()
        refreshAccountUi()
        setStatus("登录成功 ($email)，正在拉取云端书库与阅读进度…")
        runFullSync()
    }

    private fun runFullSync() {
        binding.btnSyncAll.isEnabled = false
        setStatus("正在与 Readest 云端双向同步…")
        lifecycleScope.launch {
            val report = syncManager.syncAll()
            binding.btnSyncAll.isEnabled = true
            refreshAccountUi()
            if (report.error != null) {
                setStatus("同步出错：${report.error}")
            } else {
                setStatus(
                    "同步完成：书籍 ↓${report.booksPulled}/↑${report.booksPushed}，" +
                        "进度 ↓${report.configsPulled}/↑${report.configsPushed}，" +
                        "笔记 ↓${report.notesPulled}/↑${report.notesPushed}"
                )
            }
        }
    }

    private fun refreshAccountUi() {
        val loggedIn = prefs.isLoggedIn
        binding.cardSignedIn.visibility = if (loggedIn) View.VISIBLE else View.GONE
        binding.cardSignIn.visibility = if (loggedIn) View.GONE else View.VISIBLE

        if (loggedIn) {
            val email = prefs.userEmail?.ifBlank { prefs.userId } ?: "Readest 用户"
            binding.tvAccountEmail.text = getString(R.string.auth_signed_in_as, email)
            val ts = prefs.lastSyncedAtMs
            val timeStr = if (ts > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts))
            } else {
                getString(R.string.auth_never_synced)
            }
            binding.tvLastSync.text = getString(R.string.auth_last_sync, timeStr)
        }
    }

    private fun setStatus(msg: String) {
        binding.tvSyncStatus.visibility = View.VISIBLE
        binding.tvSyncStatus.text = msg
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun onDestroy() {
        devicePollJob?.cancel()
        super.onDestroy()
    }
}
