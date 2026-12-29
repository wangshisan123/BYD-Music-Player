package com.cheji.music

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.*
import android.widget.*
import kotlin.math.roundToInt

open class CabinUi : Activity() {
    protected val appearance by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    protected val ratio get() = stage.width.toFloat()/stage.height.coerceAtLeast(1)
    protected val square get() = ratio <= 1.32f
    protected val narrow get() = ratio <= .87f
    protected val dockMode get() = !narrow && !square && ratio >= 1.50f
    protected val columns get() = when {
        narrow -> 2
        ratio <= 1.05f -> 3
        dockMode && ratio < 2.0f -> 4
        dockMode -> 5
        ratio <= 1.55f -> 4
        ratio < 1.95f -> 5
        else -> 6
    }
    protected val margin get() = if(narrow) 16 else if(square) 24 else 36
    protected val day get() = when(appearance.getInt("theme",0)){
        1 -> true
        2 -> resources.configuration.uiMode and 48 == 16
        else -> false
    }
    protected val fontScale get() = 1f + .10f * appearance.getInt("font",0)
    val ink get() = if(day) 0xffa63817.toInt() else 0xffffab90.toInt()
    val paper get() = if(day) 0xff202331.toInt() else 0xfffffaf6.toInt()
    val dark get() = if(day) Color.WHITE else 0xff191724.toInt()
    val soft get() = if(day) 0xff515566.toInt() else 0xcafffaf6.toInt()
    val glass get() = if(day) 0x1106071b else 0x18ffffff
    val surface get() = if(day) 0xfffffaf7.toInt() else 0xff1b1c2b.toInt()
    val full = -1
    val wrap = -2
    lateinit var stage: FrameLayout
    private val scale get() = minOf(stage.width / when {
        narrow -> 480f
        ratio<=1.05f -> 600f
        square -> 710f
        ratio<1.55f -> 810f
        else -> 1000f
    },stage.height/448f)
    fun u(n: Int) = (n*scale).roundToInt()
    fun h(n: Int) = (n*stage.height/1000f).roundToInt()
    fun box(c: Int, radius: Int=12) = GradientDrawable().apply {
        setColor(c)
        cornerRadius = u(radius).toFloat()
    }
    fun View.tap(action: ()->Unit) {
        isFocusable = true
        foreground = RippleDrawable(ColorStateList.valueOf(0x36FFFFFF),null,box(paper,12))
        setOnClickListener { action() }
    }
    fun View.pad(x: Int,y: Int=0) = setPadding(u(x),u(y),u(x),u(y))
    fun row() = LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
    fun col() = row().apply { orientation=LinearLayout.VERTICAL }
    fun LinearLayout.add(v: View, w: Int=wrap, size: Int=full, weight: Float=0f) {
        addView(v, LinearLayout.LayoutParams(w,size,weight))
    }
    fun FrameLayout.put(v: View, w: Int=full, size: Int=full, at: Int=Gravity.CENTER) {
        addView(v,FrameLayout.LayoutParams(w,size,at))
    }
    fun LinearLayout.space(n: Int) {
        if(orientation==LinearLayout.VERTICAL) add(Space(context),full,u(n)) else add(Space(context),u(n))
    }
    fun text(value: String, sz: Int=17, tint: Int=paper, bold: Boolean=false, center: Boolean=false) =
        TextView(this).apply {
            text=value
            setTextSize(TypedValue.COMPLEX_UNIT_PX,u(sz)*fontScale)
            setTextColor(tint)
            gravity=if(center) Gravity.CENTER else Gravity.CENTER_VERTICAL
            if(bold) typeface=Typeface.DEFAULT_BOLD
            includeFontPadding=false
            setSingleLine()
            ellipsize=TextUtils.TruncateAt.END
        }
    fun pill(title: String, primary: Boolean=false, action: ()->Unit) =
        text(title,16,if(primary)dark else paper,true,true).apply {
            pad(17)
            background=box(if(primary)ink else glass,60)
            tap(action)
        }
    fun glyph(res: Int,label: String,sz: Int=24,tint: Int?=paper,action: (()->Unit)?=null) =
        FrameLayout(this).apply {
            contentDescription=label
            put(ImageView(context).also {
                it.setImageResource(res)
                if(tint!=null) it.setColorFilter(tint)
            },u(sz),u(sz))
            if(action!=null) tap(action)
        }
    fun photo(url: String, fallback: Int=R.drawable.road, radius: Int=10) =
        FrameLayout(this).apply {
            background=box(dark,radius)
            clipToOutline=true
            put(ImageView(context).apply {
                scaleType=ImageView.ScaleType.CENTER_CROP
                setImageResource(fallback)
            })
            if(url.isNotBlank()) put(ImageView(context).apply {
                scaleType=ImageView.ScaleType.CENTER_CROP
                ImageLoader.load(this,url)
            })
        }
    fun field(hintText: String, value: String="") = EditText(this).apply {
        hint=hintText
        setText(value)
        setSelection(length())
        setTextColor(paper)
        setHintTextColor(soft)
        setTextSize(TypedValue.COMPLEX_UNIT_PX,u(18)*fontScale)
        background=box(glass)
        pad(14)
        setSingleLine()
        imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
    fun slider(label: String,limit: Int,initial: Int,accent: Int,change: (Int,Boolean)->Unit) =
        SeekBar(this).apply {
            contentDescription=label
            max=limit
            progress=initial
            progressTintList=ColorStateList.valueOf(accent)
            progressBackgroundTintList=ColorStateList.valueOf(if(day)0x44243246 else 0x55FFFFFF)
            thumbTintList=ColorStateList.valueOf(paper)
            setPadding(u(10),0,u(10),0)
            setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(b: SeekBar){ b.tag=true }
                override fun onProgressChanged(b: SeekBar,p: Int,user: Boolean){if(user) change(p,false)}
                override fun onStopTrackingTouch(b: SeekBar){b.tag=null;change(b.progress,true)}
            })
        }
    fun message(t: String) = Toast.makeText(this,t,Toast.LENGTH_SHORT).show()
    fun timeLabel(sec: Int) = "%02d:%02d".format(sec.coerceAtLeast(0)/60,sec.coerceAtLeast(0)%60)
}
