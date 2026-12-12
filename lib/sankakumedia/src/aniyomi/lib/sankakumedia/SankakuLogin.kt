package aniyomi.lib.sankakumedia

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.preference.ListPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal object SankakuLogin {
    fun preference(
        context: Context,
        source: String,
        site: String,
        api: SankakuApi,
    ) = ListPreference(context).apply {
        key = "sankaku_login_action"
        title = "$source 账号"
        entries = arrayOf("使用账号密码登录", "在 WebView 登录")
        entryValues = arrayOf("password", "web")

        fun updateSummary() {
            summary = if (api.hasWebsiteSession()) "已保存站点会话" else "登录后可打开账号内容及收藏"
        }
        updateSummary()
        setOnPreferenceChangeListener { _, action ->
            when (action) {
                "password" -> showLogin(context, source, site, api, ::updateSummary)
                "web" -> openWebsite(context, source, site)
            }
            false
        }
    }

    private fun showLogin(
        context: Context,
        source: String,
        site: String,
        api: SankakuApi,
        onSuccess: () -> Unit,
    ) {
        val username =
            EditText(context).apply {
                hint = "用户名或邮箱"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                setSingleLine()
                isSaveEnabled = false
            }
        val password =
            EditText(context).apply {
                hint = "密码"
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                transformationMethod = PasswordTransformationMethod.getInstance()
                isSaveEnabled = false
            }
        val status = TextView(context)
        val form =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val inset = (24 * context.resources.displayMetrics.density).toInt()
                setPadding(inset, 0, inset, 0)
                addView(username)
                addView(password)
                addView(status)
            }
        val scope = CoroutineScope(Dispatchers.Main)
        val dialog =
            AlertDialog
                .Builder(context)
                .setTitle("登录 $source")
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton("网页登录") { _, _ -> openWebsite(context, source, site) }
                .setPositiveButton("登录", null)
                .create()
        dialog.setOnDismissListener {
            password.text.clear()
            scope.cancel()
        }
        dialog.setOnShowListener {
            val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            submit.setOnClickListener {
                val login = username.text.toString().trim()
                val secret = password.text.toString()
                if (login.isBlank() || secret.isEmpty()) {
                    Toast.makeText(context, "请输入账号和密码", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                password.text.clear()
                status.text = "正在验证账号…"
                submit.isEnabled = false
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { api.signIn(login, secret) }
                        onSuccess()
                        Toast.makeText(context, "登录成功，返回浏览页后刷新", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: IOException) {
                        val message = (failure as? SankakuApi.LoginFailure)?.message ?: "连接网站失败，请稍后再试。"
                        status.text = message
                    } finally {
                        submit.isEnabled = true
                    }
                }
            }
        }
        dialog.show()
    }

    private fun openWebsite(
        context: Context,
        source: String,
        site: String,
    ) {
        val intent =
            Intent()
                .setClassName(context.packageName, "eu.kanade.tachiyomi.ui.webview.WebViewActivity")
                .putExtra("url_key", site)
                .putExtra("title_key", source)
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, SankakuApi.LOGIN_HINT, Toast.LENGTH_LONG).show()
        }
    }
}
