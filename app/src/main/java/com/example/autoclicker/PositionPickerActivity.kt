package com.example.autoclicker

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.example.autoclicker.databinding.ActivityPositionPickerBinding

class PositionPickerActivity : Activity() {

    private lateinit var binding: ActivityPositionPickerBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }

        binding = ActivityPositionPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.root.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE -> {
                    binding.coordText.text =
                        "X: ${event.rawX.toInt()}  Y: ${event.rawY.toInt()}\n松开确认"
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val x = event.rawX.toInt()
                    val y = event.rawY.toInt()
                    setResult(
                        RESULT_OK,
                        Intent()
                            .putExtra(EXTRA_X, x)
                            .putExtra(EXTRA_Y, y)
                    )
                    finish()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    finish()
                    true
                }

                else -> true
            }
        }
    }

    companion object {
        const val EXTRA_X = "x"
        const val EXTRA_Y = "y"
    }
}
