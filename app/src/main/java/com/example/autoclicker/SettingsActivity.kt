package com.example.autoclicker

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.example.autoclicker.databinding.ActivitySettingsBinding

/**
 * 设置页：卡片式参数（周期/触摸时长/执行次数/随机距离 PX/滑动持续时间/
 * 偏移纠正）+ 快速设置一键套用周期。取消不保存，确定保存（点位不变）。
 */
class SettingsActivity : Activity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val config = Prefs.loadConfig(this)
        binding.intervalInput.setText(config.intervalMs.toString())
        binding.durationInput.setText(config.durationMs.toString())
        binding.loopInput.setText(config.loopCount.toString())
        binding.radiusInput.setText(config.randomRadiusPx.toString())
        binding.swipeInput.setText(config.swipeDurationMs.toString())
        binding.offsetCorrectionSwitch.isChecked = config.offsetCorrection

        binding.backButton.setOnClickListener { finish() }
        binding.cancelButton.setOnClickListener { finish() }
        binding.confirmButton.setOnClickListener { saveAndFinish() }

        // 快速设置：一键填点击周期（毫秒）
        binding.quick1s.setOnClickListener { setInterval(1000L) }
        binding.quick10s.setOnClickListener { setInterval(100L) }
        binding.quick20s.setOnClickListener { setInterval(50L) }
        binding.quick30s.setOnClickListener { setInterval(33L) }
        binding.quick50s.setOnClickListener { setInterval(20L) }
        binding.quick2sOnce.setOnClickListener { setInterval(2000L) }
        binding.quick5sOnce.setOnClickListener { setInterval(5000L) }
    }

    private fun setInterval(ms: Long) {
        binding.intervalInput.setText(ms.toString())
        Toast.makeText(this, "点击周期已设为 $ms MS，点确定保存", Toast.LENGTH_SHORT).show()
    }

    private fun saveAndFinish() {
        val current = Prefs.loadConfig(this)
        val updated = current.copy(
            intervalMs = binding.intervalInput.text.toString().toLongOrNull()
                ?: current.intervalMs,
            durationMs = binding.durationInput.text.toString().toLongOrNull()
                ?: current.durationMs,
            loopCount = binding.loopInput.text.toString().toIntOrNull()
                ?: current.loopCount,
            randomRadiusPx = binding.radiusInput.text.toString().toIntOrNull()
                ?: current.randomRadiusPx,
            swipeDurationMs = binding.swipeInput.text.toString().toLongOrNull()
                ?: current.swipeDurationMs,
            offsetCorrection = binding.offsetCorrectionSwitch.isChecked
        ).clamped()
        Prefs.saveConfig(this, updated)
        Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }
}
