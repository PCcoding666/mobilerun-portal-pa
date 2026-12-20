package com.mobilerun.portal.service

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.mobilerun.portal.core.TargetDisplay
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Dedicated authenticated local endpoint. It never returns accessibility text or input values. */
internal object PrivateInputEndpoint {
    private data class Field(val key: String, val id: String, val clazz: String, val bounds: Rect, val window: Int?)
    private data class Target(val pkg: String, val display: Int, val activity: String?, val fields: List<Field>)
    private data class Lease(
        val token: String,
        val target: Target,
        val window: Int,
        val signer: String,
        val nodes: List<AccessibilityNodeInfo>,
        val until: Long,
    )
    private data class Screen(
        val root: AccessibilityNodeInfo,
        val application: AccessibilityWindowInfo,
        val windows: List<AccessibilityWindowInfo>,
    )
    private data class Node(val value: AccessibilityNodeInfo, val web: Boolean, val nearby: String)

    private const val MANUAL = "manual"
    private const val LEASE_MS = 305_000L
    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")
    private val identifier = Regex("[A-Za-z_][\\w.\$]*")
    private val resource = Regex("[a-zA-Z][\\w.]*:id/[a-zA-Z_][\\w.]*")
    private val activityName = Regex("\\.?[\\w.\$/-]{1,255}")
    private val financial = Regex(
        "银行卡|信用卡|安全码|支付|付款|交易密码|收款账号|助记词|私钥|图形验证码|图片验证码|" +
            "门牌号|出生日期|社保号|cv[vcd]|captcha|credit.?card|bank.?card|card.?number|" +
            "security.?code|secret.?key|payment|\\bpin(?:码|\\b)|pin.?code",
        RegexOption.IGNORE_CASE,
    )
    private val search = Regex(
        "搜索|查找|搜尋|search|目的地|出发地|关键[词字]|入住日期|最低价|最高价|" +
            "\\bquery\\b|url.?bar|address.?bar|location.?bar",
        RegexOption.IGNORE_CASE,
    )
    private val fieldLabels = listOf(
        "otp" to "验证码|动态码|短信码|一次性密码|\\botp\\b|one.?time|verification.?code|sms.?code",
        "app_password" to "密码|口令|password|passwd|passcode|pwd",
        "passport_number" to "护照|passport",
        "document_number" to "身份证|居民身份|national.?id|identity.?card|id.?card",
        "phone" to "手机|电话|(?<![a-z])phone(?:\\b|.?num)|telephone|cellphone|mobile.?num|\\btel\\b",
        "email" to "电子邮|邮箱|e.?mail",
        "address" to "收货地址|邮寄地址|详细地址|居住地址|通讯地址|家庭住址|联系地址|street|address",
        "app_account" to "用户名|登录名|账号|帐号|账户名|user.?name|login.?id|account",
        "name" to "姓名|联系人|收货人|收件人|full.?name|real.?name|recipient.?name|contact.?name",
    ).map { (key, pattern) -> key to Regex(pattern, RegexOption.IGNORE_CASE) }
    private val keys = fieldLabels.map { it.first }.toSet()
    private val browser = Regex("browser|chrome|firefox|chromium|\\.webview|\\.emmx|\\.opera", RegexOption.IGNORE_CASE)
    private val system = Regex(
        "^(?:android$|com\\.android\\.|com\\.google\\.android\\.(?:permissioncontroller|inputmethod|gms)(?:\\.|$)|" +
            "com\\.miui\\.(?:securitycenter|home|securityadd)(?:\\.|$))",
        RegexOption.IGNORE_CASE,
    )
    private val webView = Regex("WebView|CustomTab", RegexOption.IGNORE_CASE)
    private val placeholder = Regex("^(请输入|请填写|Enter (your|the) )", RegexOption.IGNORE_CASE)
    private val alternate = Regex("或|/|\\bor\\b", RegexOption.IGNORE_CASE)
    private val ambiguousDocument = Regex("证件号|document.?number|id.?number", RegexOption.IGNORE_CASE)
    private val bareName = Regex("(?:et |edit |input |text )?name(?: field| input| edit)?", RegexOption.IGNORE_CASE)
    private val masks = setOf('\u2022', '\u25cf', '\u2027', '\u2217', '\u25aa', '*')
    private val otpFormat = Regex("[0-9]{4,8}")

    private var lease: Lease? = null
    // Memory only. Retain these while an echo of the submitted value may still be on screen.
    private val exposed = mutableMapOf<Pair<Int, String>, Set<String>>()

    private fun status(value: String) = JSONObject().put("status", value)

    private fun target(request: JSONObject): Target {
        val pkg = request.getString("package")
        require(pkg.length <= 200 && packageName.matches(pkg))
        val display = request.getInt("displayId")
        require(display >= 0)
        val activity = if (request.isNull("activity")) null else request.getString("activity")
        require(activity == null || activityName.matches(activity))
        val arr = request.getJSONArray("fields")
        require(arr.length() <= keys.size)
        val fields = (0 until arr.length()).map { index ->
            val f = arr.getJSONObject(index)
            val box = f.getJSONArray("bounds")
            require(box.length() == 4)
            val edges = IntArray(4) { box.getInt(it) }
            require(edges.all { it in 0..100_000 })
            val rect = Rect(edges[0], edges[1], edges[2], edges[3])
            val key = f.getString("key")
            val id = f.getString("resourceId")
            val clazz = f.getString("className")
            val window = if (f.isNull("windowId")) null else f.getInt("windowId")
            require(key in keys && !rect.isEmpty && clazz.length <= 255 && identifier.matches(clazz))
            require(window == null || window >= 0)
            require(if (id.isEmpty()) window != null else id.length <= 255 && resource.matches(id) && id.startsWith("$pkg:id/"))
            Field(key, id, clazz, rect, window)
        }
        require(fields.distinctBy { it.key }.size == fields.size && fields.distinctBy { it.bounds }.size == fields.size)
        return Target(pkg, display, activity, fields)
    }

    @Suppress("DEPRECATION")
    private fun signer(service: MobilerunAccessibilityService, pkg: String): String {
        val pm = service.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
        } else {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
        }
        val cert = requireNotNull(signatures?.singleOrNull())
        return MessageDigest.getInstance("SHA-256").digest(cert.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun requireUnlocked(service: MobilerunAccessibilityService) {
        val keyguard = service.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        require(!keyguard.isDeviceLocked && !keyguard.isKeyguardLocked)
    }

    private fun displayWindows(service: MobilerunAccessibilityService): Map<Int, List<AccessibilityWindowInfo>> {
        if (Build.VERSION.SDK_INT < 30) return mapOf(0 to service.windows.orEmpty())
        val windows = service.windowsOnAllDisplays
        return (0 until windows.size()).associate { windows.keyAt(it) to windows.valueAt(it).orEmpty() }
    }

    private fun foreground(service: MobilerunAccessibilityService, target: Target): Screen {
        requireUnlocked(service)
        val windows = requireNotNull(displayWindows(service)[target.display])
        val focused = requireNotNull(windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused })
        val root = requireNotNull(focused.root)
        require(root.packageName?.toString() == target.pkg && root.windowId == focused.id)
        require(target.activity == null || target.activity == service.getPhoneState().activityName)
        return Screen(root, focused, windows)
    }

    private fun checkOverlay(screen: Screen, target: Target) {
        require(screen.windows.none { w ->
            if (w.layer <= screen.application.layer || w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                false
            } else {
                val bounds = Rect().also(w::getBoundsInScreen)
                w.isActive || w.isFocused || target.fields.any { Rect.intersects(bounds, it.bounds) }
            }
        })
    }

    private fun editable(node: AccessibilityNodeInfo) =
        node.isEditable || node.isPassword || node.className?.toString()?.contains("EditText") == true

    private fun leafLabel(node: AccessibilityNodeInfo): String {
        if (!node.isVisibleToUser || editable(node) || node.childCount != 0) return ""
        return (node.text?.toString().orEmpty().ifEmpty { node.contentDescription?.toString().orEmpty() })
            .trim().takeIf { it.length <= 32 }.orEmpty()
    }

    private fun metadataKey(raw: String, unambiguous: Boolean = false): String? {
        val label = raw.replace('_', ' ').trim()
        if (financial.containsMatchIn(label)) return MANUAL
        if (search.containsMatchIn(label)) return null
        val found = fieldLabels.filter { (_, pattern) -> pattern.containsMatchIn(label) }.map { it.first }
        // "用户名" / "account name" is one account label, not a separate real-name field.
        val distinct = found.filterNot { key -> (key == "name" && "app_account" in found) ||
            (key == "app_password" && "otp" in found) }
        if ("phone" in distinct && "email" in distinct) return MANUAL
        if ("passport_number" in distinct && "document_number" in distinct) return MANUAL
        if (distinct.isEmpty() && ambiguousDocument.containsMatchIn(label)) return MANUAL
        if (distinct.isEmpty() && bareName.matches(label)) return "name"
        if (distinct.size > 1 && alternate.containsMatchIn(label)) return MANUAL
        return if (unambiguous) distinct.singleOrNull() else distinct.firstOrNull()
    }

    private fun fieldKey(node: AccessibilityNodeInfo, preceding: String): String? {
        val labels = listOfNotNull(
            node.viewIdResourceName?.substringAfterLast('/'), node.hintText?.toString(),
            node.contentDescription?.toString(), node.labeledBy?.let(::leafLabel),
            node.text?.toString()?.takeIf { node.isShowingHintText || placeholder.containsMatchIn(it) },
        ).joinToString(" ")
        val own = metadataKey(labels)
        val nearby = metadataKey(preceding, unambiguous = true)
        if (own == MANUAL || nearby == MANUAL) return MANUAL
        val type = node.inputType
        val variation = type and InputType.TYPE_MASK_VARIATION
        val text = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT
        val number = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER
        if (number && (own == "app_password" || nearby == "app_password")) return MANUAL
        if (text && variation in setOf(InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)) {
            return MANUAL
        }
        val textPassword = text && variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        val numberPassword = number && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        if (node.isPassword || textPassword || numberPassword) {
            if (own == "otp" || (own == null && nearby == "otp")) return "otp"
            if (number || (!textPassword && own != "app_password" && nearby != "app_password")) return MANUAL
            return "app_password"
        }
        if (search.containsMatchIn(labels.replace('_', ' '))) return null
        if (own != null) return own
        if (type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_PHONE) return "phone"
        if (text) {
            when (variation) {
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS -> return "email"
                InputType.TYPE_TEXT_VARIATION_PERSON_NAME -> return "name"
                InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS -> return "address"
            }
        }
        return nearby
    }

    private fun visit(root: AccessibilityNodeInfo, each: (Node) -> Unit) {
        val queue = ArrayDeque<Node>()
        queue.add(Node(root, false, ""))
        var visited = 0
        while (queue.isNotEmpty()) {
            require(++visited <= 4096)
            val (node, ancestorWeb, nearby) = queue.removeFirst()
            if (!node.isVisibleToUser) continue
            val web = ancestorWeb || webView.containsMatchIn(node.className?.toString().orEmpty())
            each(Node(node, web, nearby))
            var preceding = ""
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (!child.isVisibleToUser) continue
                queue.add(Node(child, web, preceding))
                preceding = leafLabel(child)
            }
        }
    }

    private fun blank(node: AccessibilityNodeInfo): Boolean {
        val actual = node.text?.toString().orEmpty()
        if (actual.isEmpty()) return true
        val hint = node.hintText?.toString().orEmpty()
        return node.isShowingHintText && !actual.all { it in masks } &&
            (hint.isEmpty() || actual == hint)
    }

    private fun matches(field: Field, node: AccessibilityNodeInfo): Boolean =
        field.id == node.viewIdResourceName.orEmpty() && field.clazz == node.className?.toString() &&
            (field.window == null || field.window == node.windowId) &&
            field.bounds == Rect().also(node::getBoundsInScreen)

    // Match the native editable node itself, without changing focus or using coordinates to type.
    private fun matchingNodes(screen: Screen, target: Target): List<AccessibilityNodeInfo> {
        checkOverlay(screen, target)
        val found = mutableMapOf<Field, AccessibilityNodeInfo>()
        visit(screen.root) { (node, web, nearby) ->
            if (editable(node)) {
                val field = target.fields.singleOrNull { matches(it, node) }
                if (field != null) {
                    require(!web && node.isEditable && node.isEnabled && node.packageName?.toString() == target.pkg)
                    require(fieldKey(node, nearby) == field.key)
                    require(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                    require(found.put(field, node) == null)
                }
            }
        }
        return target.fields.map { requireNotNull(found[it]) }
    }

    private fun normalized(text: String) = text.filter { it.isLetterOrDigit() }.lowercase()

    private data class ValueEcho(val raw: String, val comparable: String, val word: Regex?) {
        fun appears(text: String): Boolean {
            if (comparable.length >= 2) {
                return text.contains(raw, ignoreCase = true) || normalized(text).contains(comparable)
            }
            return word?.containsMatchIn(text) == true
        }
    }

    private fun ensureSafe(service: MobilerunAccessibilityService, target: Target, known: Set<String>?) {
        requireUnlocked(service)
        val all = displayWindows(service)
        val displayManager = service.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val relevant = all.entries.filter { (id, _) -> displayManager.getDisplay(id) != null }
        require(relevant.any { (id, _) -> id == 0 })
        if (displayManager.getDisplay(target.display) != null) require(relevant.any { (id, _) -> id == target.display })
        val echoes = known.orEmpty().map { raw ->
            val comparable = normalized(raw)
            ValueEcho(raw, comparable, if (comparable.length < 2) {
                Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(raw) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
            } else null)
        }
        for ((display, windows) in relevant) {
            var sawApplication = false
            for (window in windows) {
                if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && echoes.isEmpty()) continue
                val root = window.root
                if (root == null) {
                    require(window.type != AccessibilityWindowInfo.TYPE_APPLICATION && !window.isActive && !window.isFocused)
                    continue
                }
                val pkg = root.packageName?.toString().orEmpty()
                if (!root.isVisibleToUser) {
                    // A dialog can temporarily obscure the original form without closing it.
                    require(pkg != target.pkg)
                    continue
                }
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    require(pkg.isNotEmpty())
                    sawApplication = true
                }
                // Manual input and process loss leave no reliable echo fingerprint. Keep the hold
                // while any window of the original app is still visible, including behind a dialog.
                if (known == null) require(pkg != target.pkg)
                if (echoes.isEmpty()) continue
                visit(root) { (node, _, nearby) ->
                    val suspectedEcho = listOfNotNull(
                        node.text, node.contentDescription, node.error, node.hintText,
                        if (Build.VERSION.SDK_INT >= 28) node.tooltipText else null,
                        if (Build.VERSION.SDK_INT >= 28) node.paneTitle else null,
                        if (Build.VERSION.SDK_INT >= 30) node.stateDescription else null,
                    ).map(CharSequence::toString).any { text -> echoes.any { it.appears(text) } }
                    require(!suspectedEcho)
                    if (pkg == target.pkg && editable(node) &&
                        (fieldKey(node, nearby) != null || target.fields.any { matches(it, node) })) {
                        require(blank(node))
                    }
                }
            }
            if (display == 0 || display == target.display) require(sawApplication)
        }
    }

    private fun checkReadback(node: AccessibilityNodeInfo, value: String): Boolean {
        if (!node.refresh() || node.isShowingHintText) return false
        val text = node.text?.toString() ?: return false
        return text == value || (node.isPassword && text.length == value.length && text.all { it in masks })
    }

    @Synchronized fun handle(request: JSONObject): JSONObject {
        // Parsing and accessibility exceptions can contain input. Return only a fixed status.
        return try {
            val service = requireNotNull(MobilerunAccessibilityService.getInstance())
            val target = target(request)
            val origin = target.display to target.pkg
            val action = request.getString("action")
            if (action == "safe") {
                ensureSafe(service, target, exposed[origin])
                exposed.remove(origin)
                return status("safe")
            }

            require(target.display == (TargetDisplay.id ?: 0) && target.fields.isNotEmpty())
            require(!browser.containsMatchIn(target.pkg) && !system.containsMatchIn(target.pkg) && target.pkg != service.packageName)
            val screen = foreground(service, target)
            val nodes = matchingNodes(screen, target)
            val signer = signer(service, target.pkg)
            if (action == "probe") {
                require(nodes.all(::blank))
                val token = UUID.randomUUID().toString()
                lease = Lease(token, target, screen.root.windowId, signer, nodes, SystemClock.elapsedRealtime() + LEASE_MS)
                return status("ready").put("probeToken", token).put("signer", signer)
            }

            require(action == "fill")
            val proof = requireNotNull(lease)
            require(proof.token == request.getString("probeToken"))
            lease = null
            require(proof.target == target && proof.window == screen.root.windowId && proof.signer == signer &&
                SystemClock.elapsedRealtime() <= proof.until && nodes == proof.nodes && nodes.all(::blank))
            val submitted = request.getJSONObject("values")
            require(submitted.keys().asSequence().toSet() == target.fields.map { it.key }.toSet())
            val values = target.fields.map { field ->
                val value = submitted.getString(field.key)
                require(value.isNotEmpty() && value.length <= 1024 && value.none { it.isISOControl() })
                require(field.key != "otp" || otpFormat.matches(value))
                value
            }
            for ((index, value) in values.withIndex()) {
                require((TargetDisplay.id ?: 0) == target.display)
                val current = foreground(service, target)
                require(current.root.windowId == proof.window)
                val node = matchingNodes(current, target)[index]
                require(node == proof.nodes[index] && blank(node))
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                // Track possible writes before invoking Android, including unacknowledged writes.
                exposed[origin] = exposed[origin].orEmpty() + value
                require(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                require(checkReadback(node, value))
            }
            status("filled")
        } catch (_: Exception) {
            status(MANUAL)
        }
    }
}
