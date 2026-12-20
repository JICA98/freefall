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

    const val IME_PKG = "com.google.android.inputmethod.latin"
    const val KEYBOARD_TOP = 1500

    /**
     * A keyboard window the way Gboard and the AOSP keyboard report it: one view with a node
     * for every key (four rows of letters, digits as hints and the bottom row), under a full
     * screen root. [suggestions] fills the strip above the keys.
     */
    fun keyboard(suggestions: List<String> = emptyList()): RawNode {
        val root = RawNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = W, bottom = H)
        val strip = RawNode(
            className = "android.widget.LinearLayout", rid = "$IME_PKG:id/suggestion_strip_view",
            left = 0, top = KEYBOARD_TOP, right = W, bottom = KEYBOARD_TOP + 120,
        )
        root.add(strip)
        // Every keyboard has a key or two in the strip; they are described, not written out.
        strip.add(
            RawNode(
                className = "android.widget.ImageButton", rid = "$IME_PKG:id/suggestions_strip_voice_key", desc = "Voice input",
                left = W - 95, top = KEYBOARD_TOP, right = W, bottom = KEYBOARD_TOP + 120, clickable = true,
            )
        )
        if (suggestions.isNotEmpty()) {
            val w = (W - 95) / suggestions.size
            suggestions.forEachIndexed { i, word ->
                strip.add(
                    RawNode(
                        className = "android.widget.TextView", text = word, clickable = true,
                        left = i * w, top = KEYBOARD_TOP, right = (i + 1) * w, bottom = KEYBOARD_TOP + 120,
                    )
                )
            }
        }
        val keys = RawNode(
            className = "android.view.View", rid = "$IME_PKG:id/keyboard_view",
            left = 0, top = KEYBOARD_TOP + 120, right = W, bottom = H - 100,
        )
        root.add(keys)
        val rows = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
        rows.forEachIndexed { r, letters ->
            val w = W / letters.length
            letters.forEachIndexed { i, ch ->
                keys.add(
                    RawNode(
                        className = "android.inputmethodservice.Keyboard\$Key", desc = ch.toString(), clickable = true,
                        left = i * w, top = KEYBOARD_TOP + 120 + r * 130, right = (i + 1) * w, bottom = KEYBOARD_TOP + 250 + r * 130,
                    )
                )
            }
        }
        listOf("Shift", "Delete", "Symbols", "Emoji", ",", "Space", ".", "Search").forEachIndexed { i, name ->
            keys.add(
                RawNode(
                    className = "android.inputmethodservice.Keyboard\$Key", desc = name, clickable = true,
                    left = i * 135, top = KEYBOARD_TOP + 640, right = (i + 1) * 135, bottom = H - 100,
                )
            )
        }
        return root
    }

    /** Settings search after typing "wifi": the query field, a back button and [results] rows above the keyboard. */
    fun settingsSearch(results: Int = 6): RawNode {
        val root = RawNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = W, bottom = H)
        root.add(
            RawNode(
                className = "android.widget.ImageButton", desc = "Back", left = 0, top = 120, right = 150, bottom = 270,
                clickable = true, focusable = true,
            )
        )
        root.add(
            RawNode(
                className = "android.widget.EditText", rid = "android:id/search_src_text", text = "wifi",
                left = 150, top = 120, right = 930, bottom = 270, clickable = true, editable = true, focusable = true, focused = true,
            )
        )
        root.add(
            RawNode(
                className = "android.widget.ImageView", rid = "android:id/search_close_btn", desc = "Clear text",
                left = 930, top = 120, right = W, bottom = 270, clickable = true, focusable = true,
            )
        )
        val list = RawNode(
            className = "androidx.recyclerview.widget.RecyclerView", rid = "$PKG:id/list_results",
            left = 0, top = 270, right = W, bottom = H, scrollable = true, focusable = true,
        )
        root.add(list)
        val titles = listOf(
            "Wi-Fi" to "Network & internet",
            "Wi-Fi calling" to "Network & internet > SIMs",
            "Wi-Fi hotspot" to "Network & internet > Hotspot & tethering",
            "Wi-Fi Direct" to "Network & internet > Internet > Network preferences",
            "Turn on Wi-Fi automatically" to "Network & internet > Internet > Network preferences",
            "Wi-Fi data usage" to "Network & internet > Internet",
            "Wi-Fi scanning" to "Location > Location services",
            "Wi-Fi control" to "Apps > Special app access",
        )
        for (i in 0 until results) {
            val (title, path) = titles[i % titles.size]
            list.add(row(title, path, 290 + i * ROW_H))
        }
        return root
    }

    /** An app window with the keyboard window above it, as `service.windows` lists them. */
    fun withKeyboard(app: RawNode, keyboard: RawNode = keyboard(), pkg: String = PKG, act: String = ACT) = Snapshot(
        windows = listOf(
            RawWindow(keyboard, IME_PKG, RawWindow.TYPE_INPUT_METHOD),
            RawWindow(app, pkg, RawWindow.TYPE_APPLICATION, true),
        ),
        pkg = pkg, activity = act, screenW = W, screenH = H, rotation = 0, imeVisible = true,
    )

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
