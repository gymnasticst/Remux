package io.rustterm.terminal

/** System APT maintenance is exclusive; no guest tabs may start during it. */
internal object SessionAdmission {
    fun allow(existing: Int, maintenanceActive: Boolean, requestMaintenance: Boolean): Boolean =
        !maintenanceActive && !(requestMaintenance && existing != 0)
}