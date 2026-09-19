package com.rimboard.keyboard.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.viewpager.widget.PagerAdapter
import androidx.viewpager.widget.ViewPager
import com.google.android.material.tabs.TabLayout
import com.rimboard.keyboard.R

/** Controls first; swipe left or tap Preview to see the interactive keyboard. */
class AppearancePages(context: Context, controls: View, preview: KeyboardPreviewView) :
    LinearLayout(context) {

    init {
        orientation = VERTICAL
        val tabs = TabLayout(context)
        val previewPage = ScrollView(context).apply {
            isFillViewport = true
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(TextView(context).apply {
                    setText(R.string.keyboard_preview_hint)
                    val pad = (20 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad, pad, pad)
                })
                addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            })
        }
        val pages = listOf(controls, previewPage)
        val pager = object : ViewPager(context) {
            override fun canScroll(v: View, checkV: Boolean, dx: Int, x: Int, y: Int): Boolean =
                // Keep long presses, space swipes and key gestures inside the
                // keyboard. Page swipes remain available in the surrounding area.
                v is KeyboardPreviewView || super.canScroll(v, checkV, dx, x, y)
        }.apply {
            id = R.id.appearance_pager
            adapter = object : PagerAdapter() {
                override fun getCount() = pages.size
                override fun isViewFromObject(view: View, item: Any) = view === item
                override fun instantiateItem(container: ViewGroup, position: Int): Any =
                    pages[position].also { container.addView(it) }
                override fun destroyItem(container: ViewGroup, position: Int, item: Any) {
                    container.removeView(item as View)
                }
                override fun getPageTitle(position: Int): CharSequence = context.getString(
                    if (position == 0) R.string.cat_look else R.string.keyboard_preview_title
                )
            }
            addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
                override fun onPageSelected(position: Int) {
                    preview.setPageVisible(position == 1)
                    if (position == 1) preview.refresh()
                }
            })
        }
        preview.setPageVisible(false)
        addView(tabs, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(pager, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        tabs.setupWithViewPager(pager)
    }
}
