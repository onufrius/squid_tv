package ru.local.squidproxy

import org.junit.Assert.assertEquals
import org.junit.Test

class ActiveProfileNameTest {
    @Test
    fun renameActiveProfileKeepsItActiveAndUpdatesProxySettings() {
        val oldSettings = ProxySettings(host = "old.example", port = 3128)
        val newSettings = ProxySettings(host = "new.example", port = 1080)
        val saved = SavedSettings(
            proxy = oldSettings,
            profiles = listOf(ProxyProfile("Work", oldSettings)),
            activeProfileName = "Work"
        )

        val renamed = renameProxyProfile(saved, "Work", "Office", newSettings)

        assertEquals("Office", renamed?.activeProfileName)
        assertEquals(newSettings, renamed?.proxy)
        assertEquals("Office", renamed?.resolveActiveProfileName())
        assertEquals(newSettings, renamed?.resolveActiveProfile())
    }

    @Test
    fun renameInactiveProfileKeepsCurrentActiveProfile() {
        val work = ProxySettings(host = "work.example")
        val personal = ProxySettings(host = "personal.example")
        val saved = SavedSettings(
            proxy = work,
            profiles = listOf(
                ProxyProfile("Work", work),
                ProxyProfile("Personal", personal)
            ),
            activeProfileName = "Work"
        )

        val renamed = renameProxyProfile(
            saved,
            "Personal",
            "Private",
            personal.copy(port = 1080)
        )

        assertEquals("Work", renamed?.activeProfileName)
        assertEquals(work, renamed?.proxy)
        assertEquals(null, renamed?.profiles?.firstOrNull { it.name == "Personal" })
        assertEquals("Private", renamed?.profiles?.firstOrNull { it.name == "Private" }?.name)
    }

    @Test
    fun renameProfileRejectsDuplicateName() {
        val work = ProxySettings(host = "work.example")
        val saved = SavedSettings(
            proxy = work,
            profiles = listOf(
                ProxyProfile("Work", work),
                ProxyProfile("Personal", ProxySettings(host = "personal.example"))
            ),
            activeProfileName = "Work"
        )

        assertEquals(
            null,
            renameProxyProfile(saved, "Work", "Personal", work)
        )
    }

    @Test
    fun singleProfileIsAutomaticallyActiveWithoutMatchingProxySettings() {
        val profile = ProxyProfile(
            "Work",
            ProxySettings(host = "proxy.example", port = 3128)
        )
        val saved = SavedSettings(
            proxy = ProxySettings(),
            profiles = listOf(profile),
            activeProfileName = null
        )

        assertEquals("Work", saved.resolveActiveProfileName())
        assertEquals(profile.settings, saved.resolveActiveProfile())
    }

    @Test
    fun selectProfileUpdatesProxyAndActiveName() {
        val work = ProxySettings(host = "work.example")
        val personal = ProxySettings(host = "personal.example")
        val saved = SavedSettings(
            proxy = work,
            profiles = listOf(
                ProxyProfile("Work", work),
                ProxyProfile("Personal", personal)
            )
        )

        val selected = selectProxyProfile(saved, "personal")

        assertEquals(personal, selected?.proxy)
        assertEquals("Personal", selected?.activeProfileName)
        assertEquals(personal, selected?.resolveActiveProfile())
    }

    @Test
    fun updatingActiveProfileChangesBothProfileAndProxySettings() {
        val work = ProxySettings(host = "work.example", port = 3128)
        val personal = ProxySettings(host = "personal.example", port = 1080)
        val saved = SavedSettings(
            proxy = personal,
            profiles = listOf(
                ProxyProfile("Work", work),
                ProxyProfile("Personal", personal)
            ),
            activeProfileName = "Personal"
        )
        val updated = ProxySettings(host = "personal-new.example", port = 8888)

        val result = updateActiveProxyProfile(saved, updated)

        assertEquals(updated, result.proxy)
        assertEquals("Personal", result.activeProfileName)
        assertEquals(updated, result.resolveActiveProfile())
    }

    @Test
    fun normalizeProfilesRemovesDuplicateNamesAndKeepsLastSettings() {
        val first = ProxySettings(host = "first.example")
        val last = ProxySettings(host = "last.example")
        val normalized = normalizeProxyProfiles(
            listOf(
                ProxyProfile("Work", first),
                ProxyProfile("work", last),
                ProxyProfile("Personal", ProxySettings(host = "personal.example"))
            )
        )

        assertEquals(2, normalized.size)
        assertEquals(last, normalized.first { it.name.equals("work", ignoreCase = true) }.settings)
    }

    @Test
    fun upsertAddsAndReplacesProfilesByNameIgnoringCase() {
        val old = ProxySettings(host = "old.example", port = 3128)
        val replacement = ProxySettings(host = "new.example", port = 1080)
        val profiles = listOf(
            ProxyProfile("Work", old),
            ProxyProfile("Personal", ProxySettings(host = "personal.example", port = 3128))
        )

        val updated = upsertProxyProfile(profiles, "WORK", replacement)

        assertEquals(2, updated.size)
        assertEquals("WORK", updated.single { it.name == "WORK" }.name)
        assertEquals(replacement, updated.single { it.name == "WORK" }.settings)
        assertEquals(1, updated.count { it.name.equals("Work", ignoreCase = true) })
    }

    @Test
    fun returnsOnlyTheSelectedProfileSettings() {
        val work = ProxySettings(host = "work.example", port = 3128)
        val personal = ProxySettings(host = "personal.example", port = 1080)
        val saved = SavedSettings(
            proxy = work,
            profiles = listOf(
                ProxyProfile("Work", work),
                ProxyProfile("Personal", personal)
            ),
            activeProfileName = "Personal"
        )

        assertEquals("Personal", saved.resolveActiveProfileName())
        assertEquals(personal, saved.resolveActiveProfile())
    }

    @Test
    fun doesNotFallBackWhenNoProfileIsSelected() {
        val saved = SavedSettings(
            proxy = ProxySettings(host = "legacy.example", port = 3128),
            profiles = listOf(
                ProxyProfile("Work", ProxySettings(host = "work.example", port = 3128)),
                ProxyProfile("Personal", ProxySettings(host = "personal.example", port = 1080))
            )
        )

        assertEquals(null, saved.resolveActiveProfile())
    }

    @Test
    fun infersOneUnambiguousLegacyProfileFromSavedProxySettings() {
        val settings = ProxySettings(host = "proxy.example", port = 3128)
        val saved = SavedSettings(
            proxy = settings,
            profiles = listOf(ProxyProfile("Work", settings))
        )

        assertEquals("Work", saved.resolveActiveProfileName())
        assertEquals(settings, saved.resolveActiveProfile())
    }

    @Test
    fun doesNotInferAmbiguousLegacyProfiles() {
        val settings = ProxySettings(host = "proxy.example", port = 3128)
        val saved = SavedSettings(
            proxy = settings,
            profiles = listOf(
                ProxyProfile("Work", settings),
                ProxyProfile("Personal", settings)
            )
        )

        assertEquals(null, saved.resolveActiveProfileName())
        assertEquals(null, saved.resolveActiveProfile())
    }

    @Test
    fun explicitActiveProfileTakesPriorityOverMatchingProfiles() {
        val settings = ProxySettings(host = "proxy.example", port = 3128)
        val saved = SavedSettings(
            proxy = settings,
            profiles = listOf(
                ProxyProfile("Work", settings),
                ProxyProfile("Personal", settings)
            ),
            activeProfileName = "personal"
        )

        assertEquals("Personal", saved.resolveActiveProfileName())
    }

    @Test
    fun profileSettingsIncludeProxyExclusionsAndAppRouting() {
        val settings = ProxySettings(
            noProxy = "localhost,10.0.0.0/8",
            perAppRoutingEnabled = true,
            tunneledApps = setOf("org.example.app")
        )
        val saved = SavedSettings(
            proxy = settings,
            profiles = listOf(ProxyProfile("Office", settings)),
            activeProfileName = "Office"
        )

        assertEquals("Office", saved.resolveActiveProfileName())
        assertEquals(settings.noProxy, saved.profiles.single().settings.noProxy)
        assertEquals(settings.tunneledApps, saved.profiles.single().settings.tunneledApps)
    }
}
