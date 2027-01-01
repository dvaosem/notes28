package com.dvaosem.notes28.ui

import android.content.Context
import android.util.AttributeSet
import android.view.ActionMode
import android.webkit.WebView

/** WebView, ktorý vie v texte poznámky skryť systémové plávajúce menu výberu (N28 má vlastné). */
class N28WebView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : WebView(context, attrs) {
    @Volatile var hideSelMenu = false

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? =
        if (hideSelMenu && type == ActionMode.TYPE_FLOATING) null else super.startActionMode(callback, type)
}
