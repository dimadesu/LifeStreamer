package com.dimadesu.lifestreamer.ui.help

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.dimadesu.lifestreamer.databinding.ActivityUvcHelpBinding
import com.dimadesu.lifestreamer.ui.applySystemBarAndCutoutPadding
import com.dimadesu.lifestreamer.ui.enableEdgeToEdgeForDarkBackground

class UvcHelpActivity : AppCompatActivity() {
    private lateinit var binding: ActivityUvcHelpBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdgeForDarkBackground()
        super.onCreate(savedInstanceState)
        binding = ActivityUvcHelpBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarAndCutoutPadding()

        // Enable back button in action bar
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "USB Source Help"
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
