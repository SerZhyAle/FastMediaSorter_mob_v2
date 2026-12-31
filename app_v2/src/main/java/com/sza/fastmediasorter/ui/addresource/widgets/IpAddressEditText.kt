package com.sza.fastmediasorter.ui.addresource.widgets

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.widget.EditText
import androidx.core.content.ContextCompat
import com.google.android.material.textfield.TextInputEditText
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.IpAddressInputFilter
import timber.log.Timber

/**
 * Custom EditText for IP address input with validation highlighting.
 * - Red highlight for invalid IP addresses
 * - Automatic character filtering (digits, dots, letters, dash, underscore)
 * - Auto-correction: comma/space → dot
 */
class IpAddressEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    // The AppCompat attribute is the one TextInputLayout's theme overlay restyles; the platform one
    // bypasses it and leaves this field shorter than its neighbours.
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : TextInputEditText(context, attrs, defStyleAttr) {

    private var validationEnabled = true

    /** The field that receives the port of a "host:port" entry. */
    var portField: EditText? = null

    init {
        // Apply IP address input filter
        filters = arrayOf(IpAddressInputFilter())
        
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        maxLines = 1
        
        // Add text watcher for validation
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            
            override fun afterTextChanged(s: Editable?) {
                if (validationEnabled) {
                    validateAndHighlight(s?.toString())
                }
            }
        })
    }
    
    /**
     * Splits a "host:port" entry between this field and [portField]. Callers run it before reading
     * the address; it is not done per keystroke, where the first port digit would already split.
     */
    fun commitHostPort() {
        val target = portField ?: return
        val entry = IpAddressInputFilter.splitHostPort(text?.toString().orEmpty()) ?: return
        setText(entry.host)
        setSelection(text?.length ?: 0)
        target.setText(entry.port.toString())
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        if (!focused) {
            commitHostPort()
        }
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        val handled = super.onTextContextMenuItem(id)
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            commitHostPort()
        }
        return handled
    }

    /**
     * Enable or disable validation highlighting
     */
    fun setValidationEnabled(enabled: Boolean) {
        validationEnabled = enabled
        if (!enabled) {
            clearValidationHighlight()
        } else {
            validateAndHighlight(text?.toString())
        }
    }
    
    /**
     * Validate input and apply red highlight if invalid
     */
    private fun validateAndHighlight(input: String?) {
        if (input.isNullOrEmpty()) {
            clearValidationHighlight()
            return
        }
        
        val isValid = isValidIpOrHostname(input)
        
        if (isValid) {
            clearValidationHighlight()
        } else {
            applyErrorHighlight()
        }
        
        Timber.d("IP validation: '$input' -> ${if (isValid) "valid" else "invalid"}")
    }
    
    /**
     * Check if input is a valid IP address or hostname
     */
    private fun isValidIpOrHostname(input: String): Boolean {
        val host = IpAddressInputFilter.splitHostPort(input)?.host ?: input
        return isValidIpv4(host) || isValidHostname(host)
    }
    
    /**
     * Validate IPv4 address (e.g., 192.168.1.1)
     */
    private fun isValidIpv4(input: String): Boolean {
        val parts = input.split(".")
        
        // IPv4 must have exactly 4 octets
        if (parts.size != 4) {
            return false
        }
        
        // Each octet must be 0-255
        return parts.all { part ->
            part.toIntOrNull()?.let { it in 0..255 } ?: false
        }
    }
    
    /**
     * Validate hostname (e.g., server01, nas-storage)
     * Allows: letters, digits, dash, underscore, dots
     * Must not start/end with dash or dot
     */
    private fun isValidHostname(input: String): Boolean {
        if (input.isEmpty() || input.length > 253) {
            return false
        }
        
        // Cannot start/end with dash or dot
        if (input.startsWith("-") || input.endsWith("-") || 
            input.startsWith(".") || input.endsWith(".")) {
            return false
        }
        
        // Hostname pattern: letters, digits, dash, underscore, dots
        val hostnamePattern = Regex("^[a-zA-Z0-9._-]+$")
        if (!hostnamePattern.matches(input)) {
            return false
        }
        
        // Each label (between dots) should be valid
        val labels = input.split(".")
        return labels.all { label ->
            label.isNotEmpty() && 
            label.length <= 63 && 
            !label.startsWith("-") && 
            !label.endsWith("-")
        }
    }
    
    /**
     * Apply red background tint for invalid input
     */
    private fun applyErrorHighlight() {
        setBackgroundColor(ContextCompat.getColor(context, R.color.ip_error_background))
    }
    
    /**
     * Clear validation highlight
     */
    private fun clearValidationHighlight() {
        setBackgroundColor(Color.TRANSPARENT)
    }
    
    /**
     * Get current validation state
     */
    fun isValid(): Boolean {
        return isValidIpOrHostname(text?.toString() ?: "")
    }
}
