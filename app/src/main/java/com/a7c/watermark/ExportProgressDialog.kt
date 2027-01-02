package com.a7c.watermark

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Small modal card that shows export progress: which file is being handled, what phase it is in
 * (copying / HEVC transcode percent) and an overall bar across the whole batch.
 *
 * All update() calls must happen on the main thread.
 */
class ExportProgressDialog(context: Context) {

    private val dialog = Dialog(context)
    private val tvTitle: TextView
    private val tvFile: TextView
    private val tvPhase: TextView
    private val tvPercent: TextView
    private val bar: ProgressBar

    init {
        val v = LayoutInflater.from(context).inflate(R.layout.dialog_export_progress, null)
        tvTitle = v.findViewById(R.id.tvProgTitle)
        tvFile = v.findViewById(R.id.tvProgFile)
        tvPhase = v.findViewById(R.id.tvProgPhase)
        tvPercent = v.findViewById(R.id.tvProgPercent)
        bar = v.findViewById(R.id.pbExport)
        dialog.setContentView(v)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val w = (context.resources.displayMetrics.widthPixels * 0.86f).toInt()
            setLayout(w, WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    fun show() {
        if (!dialog.isShowing) dialog.show()
    }

    /**
     * @param done files already finished in this batch
     * @param total files selected
     * @param name current file name
     * @param phase short status text, e.g. "转码 HEVC" / "写入相册"
     * @param fraction progress inside the current file, 0f..1f
     */
    fun update(done: Int, total: Int, name: String, phase: String, fraction: Float) {
        if (!dialog.isShowing) return
        val cur = done.coerceAtLeast(0).coerceAtMost(total)
        val f = fraction.coerceIn(0f, 1f)
        val overall = ((cur + f) / total.coerceAtLeast(1) * 1000f).toInt().coerceIn(0, 1000)
        tvTitle.text = "正在导出 ${(cur + 1).coerceAtMost(total)}/$total"
        tvFile.text = name
        tvPhase.text = phase
        tvPercent.text = "${overall / 10}%"
        bar.progress = overall
    }

    fun finish(total: Int) {
        if (!dialog.isShowing) return
        tvTitle.text = "导出完成（$total/$total）"
        tvPhase.text = "正在刷新列表…"
        tvPercent.text = "100%"
        bar.progress = 1000
    }

    fun dismiss() {
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: Exception) {
        }
    }
}
