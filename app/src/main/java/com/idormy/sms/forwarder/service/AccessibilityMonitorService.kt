package com.idormy.sms.forwarder.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.gson.Gson
import com.idormy.sms.forwarder.entity.MsgInfo
import com.idormy.sms.forwarder.utils.Log
import com.idormy.sms.forwarder.utils.Worker
import com.idormy.sms.forwarder.workers.SendWorker
import java.util.Date
import java.util.concurrent.ConcurrentHashMap


/**
 * ============================================================================
 * 无障碍服务：捕获用户在微信/钉钉等APP中主动发出的消息
 * ============================================================================
 * 原理：
 *   1. 持续监听输入框文本变化，缓存最后一次输入内容（按包名索引）
 *   2. 监听发送按钮点击事件，点击瞬间读取缓存文本
 *   3. 构造 MsgInfo(type="app", simInfo="[发] 聊天标题") 并丢给 SendWorker
 *
 * 安全边界：
 *   - 不Root、不Hook、不破解微信/钉钉协议
 *   - 仅使用 Android 原生 AccessibilityService API 读取可见UI节点
 *   - 所有捕获数据走 SmsForwarder 原有 SendWorker 规则引擎，零额外网络行为
 * ============================================================================
 */
@SuppressLint("NewApi")
class AccessibilityMonitorService : AccessibilityService() {

    companion object {
        private const val TAG = "AccessibilityMonitor"

        // 目标应用包名（可按需扩展）
        private const val PKG_WECHAT = "com.tencent.mm"
        private const val PKG_DINGTALK = "com.alibaba.android.rimet"
        private val TARGET_PACKAGES = setOf(PKG_WECHAT, PKG_DINGTALK)

        // 发送按钮文本匹配（降级兜底，兼容大部分版本）
        private val SEND_BUTTON_TEXTS = setOf("发送", "Send")

        // 资源ID关键词（辅助判断，不同版本可能变化）
        private val SEND_ID_KEYS = setOf("send", "btn_send", "button_send", "msg_send", "b8t", "chatting_send_btn")
        private val INPUT_ID_KEYS = setOf("input", "edit", "chatting_content_et", "et_input", "bkk")
        private val TITLE_ID_KEYS = setOf("title", "action_bar_title", "tv_title", "gd", "e3")

        // 线程安全的输入缓存：Key=包名, Value=最新输入文本
        private val inputCache = ConcurrentHashMap<String, String>()

        // ============ 工具方法（供UI层调用） ============

        fun isEnabled(context: Context): Boolean {
            val am = context.getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityService.FEEDBACK_GENERIC)
            return enabledServices.any {
                it.resolveInfo.serviceInfo.packageName == context.packageName
                        && it.resolveInfo.serviceInfo.name == AccessibilityMonitorService::class.java.name
            }
        }

        fun toggleService(context: Context) {
            val pm = context.packageManager
            val component = ComponentName(context.applicationContext, AccessibilityMonitorService::class.java)
            pm.setComponentEnabledSetting(
                component,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
            pm.setComponentEnabledSetting(
                component,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }

        fun openSystemSettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        }
    }

    override fun onServiceConnected() {
        Log.d(TAG, "无障碍服务已连接，目标包名: $TARGET_PACKAGES")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString() ?: return
        if (!TARGET_PACKAGES.contains(pkg)) return

        try {
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    handleTextChanged(event, pkg)
                }
                AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                    handleClicked(event, pkg)
                }
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    // 窗口切换时清空对应包名的缓存，避免跨会话误报
                    inputCache.remove(pkg)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "onAccessibilityEvent error: ${e.message}")
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "无障碍服务被系统中断")
    }

    // ==================== 事件处理 ====================

    private fun handleTextChanged(event: AccessibilityEvent, pkg: String) {
        val source = event.source ?: return
        if (!isInputNode(source)) {
            source.recycle()
            return
        }
        val text = source.text?.toString() ?: ""
        inputCache[pkg] = text
        source.recycle()
    }

    private fun handleClicked(event: AccessibilityEvent, pkg: String) {
        val source = event.source
        val isSend = if (source != null) {
            val result = isSendButton(source, pkg)
            source.recycle()
            result
        } else false

        if (!isSend) return

        // 从根节点重新扫描，确保拿到最新标题和输入框内容
        val root = rootInActiveWindow
        val content: String
        val title: String

        if (root != null) {
            try {
                // 1. 尝试从当前窗口实时读取输入框（比缓存更准）
                val liveInput = findInputText(root, pkg)
                content = liveInput.ifBlank { inputCache[pkg] ?: "" }

                if (content.isBlank()) return

                // 2. 提取聊天标题
                title = extractChatTitle(root, pkg)
            } finally {
                root.recycle()
            }
        } else {
            // 降级：无根节点时直接用缓存
            content = inputCache[pkg] ?: ""
            if (content.isBlank()) return
            title = ""
        }

        // 3. 执行转发并清空缓存
        performForward(pkg, title, content)
        inputCache.remove(pkg)
    }

    // ==================== 核心转发 ====================

    private fun performForward(pkg: String, title: String, content: String) {
        try {
            val displayTitle = if (title.isNotBlank()) "[发] $title" else "[发]"
            val msgInfo = MsgInfo(
                type = "app",
                from = pkg,
                content = content,
                date = Date(),
                simInfo = displayTitle,
                simSlot = -1
            )

            Log.i(TAG, "捕获发出消息 -> pkg=$pkg, title=$displayTitle, content=$content")

            val request = OneTimeWorkRequestBuilder<SendWorker>().setInputData(
                workDataOf(Worker.SEND_MSG_INFO to Gson().toJson(msgInfo))
            ).build()
            WorkManager.getInstance(applicationContext).enqueue(request)
        } catch (e: Exception) {
            Log.e(TAG, "performForward error: ${e.message}")
        }
    }

    // ==================== 节点识别 ====================

    private fun isInputNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        val cls = node.className?.toString() ?: ""
        if (cls.contains("EditText", ignoreCase = true)) return true
        val resId = node.viewIdResourceName ?: ""
        return INPUT_ID_KEYS.any { resId.contains(it, ignoreCase = true) }
    }

    private fun isSendButton(node: AccessibilityNodeInfo, pkg: String): Boolean {
        val text = node.text?.toString() ?: ""
        if (SEND_BUTTON_TEXTS.contains(text)) return true

        val resId = node.viewIdResourceName ?: ""
        if (SEND_ID_KEYS.any { resId.contains(it, ignoreCase = true) }) return true

        // 钉钉ImageButton兜底
        if (pkg == PKG_DINGTALK) {
            val cls = node.className?.toString() ?: ""
            if ((cls.contains("ImageButton") || cls.contains("ImageView"))
                && resId.contains("send", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    // ==================== 输入框与标题查找 ====================

    private fun findInputText(root: AccessibilityNodeInfo, pkg: String): String {
        // 优先按资源ID查找
        for (key in INPUT_ID_KEYS) {
            val nodes = root.findAccessibilityNodeInfosByViewId("$pkg:id/$key")
            if (nodes.isNotEmpty()) {
                val text = nodes[0].text?.toString() ?: ""
                nodes.forEach { it.recycle() }
                if (text.isNotBlank()) return text
            }
        }
        // 兜底：深度遍历找 EditText
        return traverseForInput(root)
    }

    private fun traverseForInput(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        if (isInputNode(node)) {
            return node.text?.toString() ?: ""
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = traverseForInput(child)
            if (result.isNotBlank()) return result
        }
        return ""
    }

    private fun extractChatTitle(root: AccessibilityNodeInfo, pkg: String): String {
        // 1. 资源ID精确匹配
        for (key in TITLE_ID_KEYS) {
            val nodes = root.findAccessibilityNodeInfosByViewId("$pkg:id/$key")
            if (nodes.isNotEmpty()) {
                val text = nodes[0].text?.toString() ?: ""
                nodes.forEach { it.recycle() }
                if (text.isNotBlank()) return text
            }
        }

        // 2. 启发式：取第一个符合标题特征的TextView
        return traverseForTitle(root)
    }

    private fun traverseForTitle(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val cls = node.className?.toString() ?: ""
        if (cls.contains("TextView", ignoreCase = true) && !node.isEditable) {
            val text = node.text?.toString() ?: ""
            val resId = node.viewIdResourceName ?: ""
            if (text.isNotBlank()
                && text !in SEND_BUTTON_TEXTS
                && text.length < 50
                && !resId.contains("input", ignoreCase = true)
                && !resId.contains("edit", ignoreCase = true)
                && !resId.contains("send", ignoreCase = true)
            ) {
                return text
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = traverseForTitle(child)
            if (result.isNotBlank()) return result
        }
        return ""
    }
}
