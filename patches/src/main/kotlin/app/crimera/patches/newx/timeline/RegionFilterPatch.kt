package app.crimera.patches.newx.timeline

import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXTextInput
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.timeline.postfilter.newXTimelineTextModelAdapterPatch
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patches.all.misc.resources.addResourcesPatch
import app.morphe.patcher.patch.patch

@Suppress("unused")
val newXRegionFilterPatch =
    patch(
        name = "NewX: Hide posts from regions",
        description = "Hides NewX posts whose author's X-reported location matches a country or region list.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(
            addResourcesPatch,
            newXTimelineTextModelAdapterPatch,
            newXTimelineFilterPatch,
        )

        newXToggle(
            id = "newx.content.region_filter.enabled",
            category = Categories.CONTENT,
            strings = settingStrings("piko_newx_region_filter_enabled"),
            order = 260,
            defaultValue = false,
        )
        newXTextInput(
            id = "newx.content.region_filter.blocked",
            category = Categories.CONTENT,
            strings = settingStrings("piko_newx_region_filter_blocked"),
            order = 270,
            defaultValue = "",
        )
    }
