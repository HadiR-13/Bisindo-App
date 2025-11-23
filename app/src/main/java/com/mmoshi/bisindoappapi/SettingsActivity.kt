package com.mmoshi.bisindoappapi

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.mmoshi.bisindoappapi.databinding.ActivitySettingsBinding
import androidx.core.content.edit

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        val currentUrl = prefs.getString("api_url", "")
        binding.etApiUrl.setText(currentUrl)

        binding.btnSave.setOnClickListener {
            val url = binding.etApiUrl.text.toString().trim()
            prefs.edit { putString("api_url", url) }
            finish()
        }
    }
}
