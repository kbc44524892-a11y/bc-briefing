package com.bcbriefing.android.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebGuardsTest {
    @Test
    fun onlyGoogleCalendarAndTasksAreAllowed() {
        assertNotNull(GoogleProxy.allowed("https://www.googleapis.com/calendar/v3/calendars/primary/events?maxResults=1"))
        assertNotNull(GoogleProxy.allowed("https://tasks.googleapis.com/tasks/v1/lists/%40default/tasks"))
        for (bad in listOf(
            "http://www.googleapis.com/calendar/v3/calendars/primary/events",
            "https://www.googleapis.com/drive/v3/files",
            "https://www.googleapis.com/calendar/v3/calendars/../../../drive/v3/files",
            "https://www.googleapis.com/calendar/v3/calendars/%2e%2e/%2e%2e/%2e%2e/drive/v3/files",
            "https://www.googleapis.com.example.com/calendar/v3/calendars/x",
            "https://user@tasks.googleapis.com/tasks/v1/lists",
            "https://www.googleapis.com:8443/calendar/v3/calendars/x",
            "file:///data/x",
            ""
        )) assertNull(bad, GoogleProxy.allowed(bad))
    }

    @Test
    fun wrongOrNewerPagesAreRejected() {
        fun page(shell: Int) = """<html><meta name="bc-phone-page" content="1"><meta name="bc-min-shell" content="$shell"></html>"""
        assertTrue(PageStore.isUsable(page(PageStore.SHELL_VERSION)))
        assertFalse(PageStore.isUsable(page(PageStore.SHELL_VERSION + 1)))
        assertFalse(PageStore.isUsable("<html>와이파이 로그인</html>"))
        assertFalse(PageStore.isUsable(page(1).dropLast(3)))
    }

    @Test
    fun bundledPageIsUsable() {
        assertTrue(PageStore.isUsable(File("src/main/assets/page.html").readText()))
    }
}
