package com.examtranslator.demo

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.textfield.TextInputLayout

/**
 * Launcher screen. First start: saves device name + device ID in the database
 * (POST /api/device/register), then opens the dashboard. Next starts go straight to the dashboard.
 * Long-press the device name on the dashboard to come back here (rename / change server).
 */
class DeviceSetupActivity : AppCompatActivity() {

    private lateinit var store: DeviceStore
    private lateinit var api: ApiClient
    private lateinit var tilName: TextInputLayout
    private lateinit var edtName: EditText
    private lateinit var btnRegister: Button
    private lateinit var progress: ProgressBar
    private lateinit var txtServer: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DeviceStore(this)

        val editMode = intent.getBooleanExtra(EXTRA_EDIT, false)
        if (store.isRegistered && !editMode) { openDashboard(); return }

        setContentView(R.layout.activity_device_setup)
        title = if (editMode) "Device settings" else "Register device"
        api = ApiClient(store)

        tilName = findViewById(R.id.tilName)
        edtName = findViewById(R.id.edtName)
        btnRegister = findViewById(R.id.btnRegister)
        progress = findViewById(R.id.progress)
        txtServer = findViewById(R.id.txtServer)

        edtName.setText(store.deviceName)
        findViewById<TextView>(R.id.txtUid).text = store.deviceUid
        findViewById<TextView>(R.id.txtModel).text = "${DeviceStore.modelInfo()} • app ${BuildConfig.VERSION_NAME}"
        if (editMode) btnRegister.text = "SAVE & CONTINUE"

        edtName.doAfterTextChanged { tilName.error = null }
        edtName.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { doRegister(); true } else false }
        btnRegister.setOnClickListener { doRegister() }

        showServer()
        txtServer.setOnClickListener { editServer() }
    }

    private fun doRegister() {
        val name = edtName.text.toString().trim().replace(Regex("\\s+"), " ")
        if (name.isEmpty()) { tilName.error = "Device name required"; return }

        setLoading(true)
        api.register(name) { r ->
            setLoading(false)
            when (r) {
                is ApiClient.Result.Ok -> {
                    val d = r.json.getJSONObject("device")
                    store.deviceName = d.optString("device_name", name)
                    store.isRegistered = true
                    Toast.makeText(this, if (r.json.optBoolean("new_device")) "Device registered" else "Device updated", Toast.LENGTH_SHORT).show()
                    openDashboard()
                }
                is ApiClient.Result.Err -> {
                    r.fields?.optString("device_name")?.takeIf { it.isNotBlank() }?.let { tilName.error = it }
                    Toast.makeText(this, r.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setLoading(on: Boolean) {
        progress.visibility = if (on) View.VISIBLE else View.GONE
        btnRegister.isEnabled = !on
        edtName.isEnabled = !on
    }

    private fun showServer() { txtServer.text = "Server: ${store.baseUrl}  (tap to change)" }

    private fun editServer() {
        val input = EditText(this).apply { setText(store.baseUrl); setSelection(text.length) }
        AlertDialog.Builder(this)
            .setTitle("API server address")
            .setMessage("e.g. https://api.vtaai.in/")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                if (input.text.isNotBlank()) { store.baseUrl = input.text.toString(); showServer() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openDashboard() {
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    companion object {
        const val EXTRA_EDIT = "edit"
    }
}
