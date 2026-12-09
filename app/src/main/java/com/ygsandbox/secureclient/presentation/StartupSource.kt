package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.model.PackIdentity
import com.ygsandbox.secureclient.domain.model.PluginKind

internal fun InstalledPlugin.canOpenAsSource() = enabled && domainConfirmed && manifest.kind == PluginKind.Site

internal fun startupSource(plugins: List<InstalledPlugin>, selected: PackIdentity?): InstalledPlugin? {
    if (selected != null) {
        plugins.firstOrNull { it.canOpenAsSource() && it.bindingIdentity() == selected }?.let { return it }
    }
    return plugins.firstOrNull { it.canOpenAsSource() }
}
