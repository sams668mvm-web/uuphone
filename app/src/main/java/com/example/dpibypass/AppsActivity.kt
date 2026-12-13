package com.example.dpibypass

import android.app.Activity
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView

/** Настройки: автоподбор, режим «все приложения», поиск и выбор приложений. */
class AppsActivity : Activity() {

    private lateinit var list: ListView
    private lateinit var search: EditText
    private lateinit var toggleAll: Button
    private lateinit var counter: TextView
    private lateinit var listArea: View
    private lateinit var swAuto: Switch
    private lateinit var swAll: Switch

    private val main = Handler(Looper.getMainLooper())
    private var items: List<Apps.App> = emptyList()
    private var shown: List<Apps.App> = emptyList()
    private val chosen = HashSet<String>()
    private var query = ""
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        list = findViewById(R.id.list)
        search = findViewById(R.id.search)
        toggleAll = findViewById(R.id.toggle_all)
        counter = findViewById(R.id.counter)
        listArea = findViewById(R.id.list_area)
        swAuto = findViewById(R.id.sw_auto)
        swAll = findViewById(R.id.sw_all)
        findViewById<View>(R.id.back).setOnClickListener { finish() }

        swAuto.isChecked = Apps.autoSelect(this)
        swAuto.setOnCheckedChangeListener { _, v -> Apps.setAutoSelect(this, v) }
        swAll.isChecked = Apps.allApps(this)
        swAll.setOnCheckedChangeListener { _, v ->
            Apps.setAllApps(this, v)
            updateMode()
        }

        chosen.addAll(Apps.chosen(this))
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val a = shown[pos]
            if (!chosen.remove(a.pkg)) chosen.add(a.pkg)
            adapter.notifyDataSetChanged()
            updateInfo()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilter()
            }
        })
        toggleAll.setOnClickListener {
            val pkgs = shown.map { it.pkg }
            if (pkgs.isNotEmpty() && chosen.containsAll(pkgs)) chosen.removeAll(pkgs.toSet()) else chosen.addAll(pkgs)
            adapter.notifyDataSetChanged()
            updateInfo()
        }
        updateMode()

        // Список и иконки грузим в фоне, чтобы экран открывался сразу
        Thread {
            val loaded = try {
                Apps.launchable(this, true)
            } catch (e: Throwable) {
                emptyList()
            }
            main.post {
                if (isFinishing) return@post
                items = loaded
                applyFilter()
            }
        }.start()
    }

    override fun onPause() {
        Apps.save(this, chosen)
        super.onPause()
    }

    private fun updateMode() {
        val all = swAll.isChecked
        listArea.alpha = if (all) 0.35f else 1f
        search.isEnabled = !all
        toggleAll.isEnabled = !all
        list.isEnabled = !all
        // Нажатия по списку в режиме «все» игнорируем
        list.setOnTouchListener { _, _ -> all }
        updateInfo()
    }

    private fun applyFilter() {
        shown = if (query.isEmpty()) items
        else items.filter { it.label.lowercase().contains(query) || it.pkg.lowercase().contains(query) }
        adapter.notifyDataSetChanged()
        updateInfo()
    }

    private fun updateInfo() {
        val pkgs = shown.map { it.pkg }
        val allOn = pkgs.isNotEmpty() && chosen.containsAll(pkgs)
        toggleAll.text = if (allOn) "Снять все" else "Выбрать все"
        counter.text = if (swAll.isChecked) "Обход работает для всех приложений"
        else "Выбрано: ${chosen.size}" + if (query.isNotEmpty()) " · найдено: ${shown.size}" else ""
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(this@AppsActivity).inflate(R.layout.item_app, parent, false)
            val a = shown[position]
            v.findViewById<TextView>(R.id.name).text = a.label
            val icon: Drawable? = a.icon
            v.findViewById<ImageView>(R.id.icon).setImageDrawable(icon)
            val cb = v.findViewById<CheckBox>(R.id.check)
            cb.isChecked = a.pkg in chosen
            return v
        }
    }
}
