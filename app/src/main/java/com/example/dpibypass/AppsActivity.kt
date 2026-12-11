package com.example.dpibypass

import android.app.Activity
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView

/** Список приложений с галочками. Сохраняется автоматически при выходе с экрана. */
class AppsActivity : Activity() {

    private lateinit var list: ListView
    private var items: List<Apps.App> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        list = findViewById(R.id.list)
        items = Apps.launchable(this)
        list.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        list.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_multiple_choice,
            items.map { it.label }
        )
        val selected = Apps.selected(this)
        for (i in items.indices) list.setItemChecked(i, items[i].pkg in selected)
    }

    override fun onPause() {
        val chosen = HashSet<String>()
        for (i in items.indices) if (list.isItemChecked(i)) chosen.add(items[i].pkg)
        Apps.save(this, chosen)
        super.onPause()
    }
}
