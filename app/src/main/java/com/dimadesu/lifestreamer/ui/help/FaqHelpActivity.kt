package com.dimadesu.lifestreamer.ui.help

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.dimadesu.lifestreamer.databinding.ActivityFaqHelpBinding
import com.dimadesu.lifestreamer.ui.applySystemBarAndCutoutPadding
import com.dimadesu.lifestreamer.ui.enableEdgeToEdgeForDarkBackground

class FaqHelpActivity : AppCompatActivity() {
    private lateinit var binding: ActivityFaqHelpBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdgeForDarkBackground()
        super.onCreate(savedInstanceState)
        binding = ActivityFaqHelpBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarAndCutoutPadding()

        // Enable back button in action bar
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "FAQ"
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
