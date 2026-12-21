package com.dimadesu.lifestreamer.ui.help

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.dimadesu.lifestreamer.databinding.ActivityRtmpHelpBinding
import com.dimadesu.lifestreamer.ui.applySystemBarAndCutoutPadding
import com.dimadesu.lifestreamer.ui.enableEdgeToEdgeForDarkBackground

class RtmpHelpActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRtmpHelpBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdgeForDarkBackground()
        super.onCreate(savedInstanceState)
        binding = ActivityRtmpHelpBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarAndCutoutPadding()

        // Enable back button in action bar
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "RTMP Source Help"
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
