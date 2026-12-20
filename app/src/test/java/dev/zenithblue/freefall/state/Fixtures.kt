package dev.zenithblue.freefall.state

/** Hand-built hierarchies that look like Android Settings, for the JVM tests. */
object Fixtures {
    const val W = 1080
    const val H = 2400
    const val PKG = "com.android.settings"
    const val ACT = "com.android.settings.Settings"

    /** A two-line Settings row is about 72 dp, 190 px on a 1080x2400 Pixel. */
    const val ROW_H = 190

    fun text(s: String, top: Int, rid: String = "android:id/title", left: Int = 180, right: Int = 900) = RawNode(
        className = "android.widget.TextView", rid = rid, text = s,
        left = left, top = top, right = right, bottom = top + 60,
    )

    /** A clickable Settings row: LinearLayout with a title and a summary inside. */
    fun row(title: String, summary: String?, top: Int): RawNode {
        val r = RawNode(
            className = "android.widget.LinearLayout", left = 0, top = top, right = W, bottom = top + ROW_H,
            clickable = true, focusable = true,
        )
        r.add(text(title, top + 20))
        if (summary != null) r.add(text(summary, top + 100, rid = "android:id/summary"))
        return r
    }

    val settingsRows = listOf(
        "Network & internet" to "Mobile, Wi-Fi, hotspot",
        "Connected devices" to "Bluetooth, pairing",
        "Apps" to "Assistant, recent apps, default apps",
        "Notifications" to "Notification history, conversations",
        "Battery" to "100%",
        "Storage" to "42% used - 74 GB free",
        "Sound & vibration" to "Volume, haptics, Do Not Disturb",
        "Display & touch" to "Dark theme, font size, touch",
        "Wallpaper & style" to "Colors, themed icons, app grid",
        "Accessibility" to "Display, interaction, audio",
    )

    /** Settings home: search bar, a scrolling list and the ten rows that fit on screen. [banner] inserts a row on top. */
    fun settingsHome(banner: String? = null): RawNode {
        val root = RawNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = W, bottom = H)
        val search = RawNode(
            className = "android.widget.EditText", rid = "$PKG:id/search_action_bar", text = "Search settings",
            left = 45, top = 228, right = 1035, bottom = 336, clickable = true, editable = true, focusable = true,
        )
        root.add(search)
        val list = RawNode(
            className = "androidx.recyclerview.widget.RecyclerView", rid = "$PKG:id/recycler_view",
            left = 0, top = 360, right = W, bottom = H, scrollable = true, focusable = true,
        )
        root.add(list)
        var top = 380
        if (banner != null) {
            list.add(row(banner, null, top))
            top += ROW_H
        }
        for ((title, summary) in settingsRows) {
            list.add(row(title, summary, top))
            top += ROW_H
        }
        return root
    }

    fun snapshot(root: RawNode, pkg: String = PKG, act: String = ACT, ime: Boolean = false) = Snapshot(
        windows = listOf(RawWindow(root, pkg, RawWindow.TYPE_APPLICATION, true)),
        pkg = pkg, activity = act, screenW = W, screenH = H, rotation = 0, imeVisible = ime,
    )

    fun build(
        builder: ScreenStateBuilder,
        root: RawNode,
        seq: Long = 1,
        stable: Boolean = true,
        pkg: String = PKG,
        act: String = ACT,
    ): BuiltState = builder.build(snapshot(root, pkg, act), seq, stable, 100L) { 200L }
}
