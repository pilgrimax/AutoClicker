package com.example.autoclicker

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.Toast
import com.example.autoclicker.databinding.ActivityArchiveBinding
import com.example.autoclicker.databinding.ItemProfileBinding

/**
 * 存档页：把当前配置（参数+点位）保存为命名存档；点「加载」套用该存档
 * 并刷新悬浮标记；删除按钮移除存档。
 */
class ArchiveActivity : Activity() {

    private lateinit var binding: ActivityArchiveBinding
    private val profiles = mutableListOf<Profile>()
    private lateinit var adapter: ProfileAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityArchiveBinding.inflate(layoutInflater)
        setContentView(binding.root)

        profiles.addAll(Prefs.loadProfiles(this))
        adapter = ProfileAdapter()
        binding.profilesList.adapter = adapter
        updateEmptyText()

        binding.backButton.setOnClickListener { finish() }
        binding.saveProfileButton.setOnClickListener { promptSaveProfile() }
    }

    private fun updateEmptyText() {
        binding.emptyText.visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun promptSaveProfile() {
        val input = EditText(this).apply {
            hint = "存档名称"
            setText("存档 ${profiles.size + 1}")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("保存当前配置为存档")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                    .ifBlank { "存档 ${profiles.size + 1}" }
                profiles.add(Profile(name, Prefs.loadConfig(this)))
                Prefs.saveProfiles(this, profiles)
                adapter.notifyDataSetChanged()
                updateEmptyText()
                Toast.makeText(this, "已保存存档「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun loadProfile(position: Int) {
        if (position !in profiles.indices) return
        val profile = profiles[position]
        Prefs.saveConfig(this, profile.config)
        OverlayController.refreshMarkers(this)
        Toast.makeText(this, "已加载存档「${profile.name}」", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    private fun deleteProfile(position: Int) {
        if (position !in profiles.indices) return
        val name = profiles[position].name
        AlertDialog.Builder(this)
            .setTitle("删除存档")
            .setMessage("确定删除存档「$name」吗？")
            .setPositiveButton("删除") { _, _ ->
                if (position in profiles.indices) {
                    profiles.removeAt(position)
                    Prefs.saveProfiles(this, profiles)
                    adapter.notifyDataSetChanged()
                    updateEmptyText()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private inner class ProfileAdapter : BaseAdapter() {
        override fun getCount(): Int = profiles.size
        override fun getItem(position: Int): Profile = profiles[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val itemBinding = if (convertView == null) {
                ItemProfileBinding.inflate(LayoutInflater.from(parent!!.context), parent, false)
            } else {
                ItemProfileBinding.bind(convertView)
            }
            if (position in profiles.indices) {
                val profile = profiles[position]
                val c = profile.config
                itemBinding.profileName.text = profile.name
                itemBinding.profileSummary.text =
                    "周期 ${c.intervalMs}MS · 触摸 ${c.durationMs}MS · " +
                        "执行 ${if (c.loopCount == 0) "无限" else c.loopCount.toString()} 次 · " +
                        "随机 ${c.randomRadiusPx}PX · ${c.steps.size} 个点位"
                itemBinding.loadProfileButton.setOnClickListener { loadProfile(position) }
                itemBinding.deleteProfileButton.setOnClickListener { deleteProfile(position) }
            }
            return itemBinding.root
        }
    }
}
