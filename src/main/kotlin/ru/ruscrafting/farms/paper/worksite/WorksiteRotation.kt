package ru.ruscrafting.farms.paper.worksite

import org.joml.Quaternionf

// JOML 1.10.9 changed Quaternionf.dot's parameter from Quaternionf to Quaternionfc.
internal fun quaternionDot(a: Quaternionf, b: Quaternionf): Float =
    a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w
