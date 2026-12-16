package com.example.autoclicker

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.TextView

class StepAdapter(
    private val steps: MutableList<ClickStep>,
    private val onMoveUp: (Int) -> Unit,
    private val onMoveDown: (Int) -> Unit,
    private val onDelete: (Int) -> Unit
) : BaseAdapter() {

    override fun getCount(): Int = steps.size

    override fun getItem(position: Int): ClickStep = steps[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        if (position !in steps.indices) {
            return convertView ?: View(parent?.context)
        }
        val view = convertView ?: LayoutInflater.from(parent!!.context)
            .inflate(R.layout.item_step, parent, false)

        val stepText = view.findViewById<TextView>(R.id.step_text)
        val moveUp = view.findViewById<ImageButton>(R.id.move_up_button)
        val moveDown = view.findViewById<ImageButton>(R.id.move_down_button)
        val delete = view.findViewById<ImageButton>(R.id.delete_button)

        val step = steps[position]
        view.findViewById<TextView>(R.id.step_number).text = (position + 1).toString()
        stepText.text = "步骤 ${position + 1}    (${step.x}, ${step.y})"

        moveUp.isEnabled = position > 0
        moveUp.alpha = if (position > 0) 1f else 0.35f
        moveDown.isEnabled = position < steps.lastIndex
        moveDown.alpha = if (position < steps.lastIndex) 1f else 0.35f

        moveUp.setOnClickListener { onMoveUp(position) }
        moveDown.setOnClickListener { onMoveDown(position) }
        delete.setOnClickListener { onDelete(position) }

        return view
    }
}
