package com.dimadesu.lifestreamer.ui.help

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.dimadesu.lifestreamer.databinding.ActivityKnownIssuesBinding
import com.dimadesu.lifestreamer.ui.applySystemBarAndCutoutPadding
import com.dimadesu.lifestreamer.ui.enableEdgeToEdgeForDarkBackground

class KnownIssuesActivity : AppCompatActivity() {
    private lateinit var binding: ActivityKnownIssuesBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdgeForDarkBackground()
        super.onCreate(savedInstanceState)
        binding = ActivityKnownIssuesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarAndCutoutPadding()

        // Enable back button in action bar
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Known issues and workarounds"
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
