package com.stepstack.app.data

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord

/**
 * The only Health Connect permission StepStack asks for. Distance and calories are
 * estimated from steps, so no extra permissions (and no extra Play Console declarations)
 * are needed.
 */
val HEALTH_CONNECT_PERMISSIONS: Set<String> =
    setOf(HealthPermission.getReadPermission(StepsRecord::class))
