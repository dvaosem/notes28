package com.dvaosem.notes28.ui

import android.content.Context
import android.util.AttributeSet
import android.view.ActionMode
import android.view.Menu
import android.view.MenuInflater
import android.view.View
import android.webkit.WebView
import android.widget.PopupMenu

/**
 * WebView, ktorý vie v texte poznámky skryť systémové plávajúce menu výberu (N28 má vlastné).
 * Vrátiť null nestačí: Chromium by pri neúspechu zrušil výber. Preto dostane "tichý" ActionMode,
 * ktorý nič nezobrazí, ale výber ostane.
 */
class N28WebView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : WebView(context, attrs) {
    @Volatile var hideSelMenu = false

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? {
        if (!hideSelMenu || type != ActionMode.TYPE_FLOATING || callback == null) return super.startActionMode(callback, type)
        return try { SilentActionMode(context, this, callback) } catch (e: Exception) { super.startActionMode(callback, type) }
    }

    private class SilentActionMode(private val ctx: Context, anchor: View, private val cb: ActionMode.Callback) : ActionMode() {
        private val m: Menu = PopupMenu(ctx, anchor).menu
        private var done = false
        init { setType(TYPE_FLOATING) }
        override fun setTitle(title: CharSequence?) {}
        override fun setTitle(resId: Int) {}
        override fun setSubtitle(subtitle: CharSequence?) {}
        override fun setSubtitle(resId: Int) {}
        override fun setCustomView(view: View?) {}
        override fun invalidate() {}
        override fun finish() { if (!done) { done = true; cb.onDestroyActionMode(this) } }
        override fun getMenu(): Menu = m
        override fun getTitle(): CharSequence? = null
        override fun getSubtitle(): CharSequence? = null
        override fun getCustomView(): View? = null
        override fun getMenuInflater(): MenuInflater = MenuInflater(ctx)
    }
}
