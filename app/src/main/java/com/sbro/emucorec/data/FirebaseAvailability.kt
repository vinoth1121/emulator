// SPDX-FileCopyrightText: 2026 EmuCore Team
// SPDX-License-Identifier: GPL-2.0-or-later

package com.sbro.emucorec.data

import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore

/**
 * Safely accesses Firebase singletons so builds compiled without google-services.json
 * degrade cleanly instead of crashing with IllegalStateException on instantiation.
 */
internal object FirebaseAvailability {
    fun isConfigured(): Boolean = runCatching {
        FirebaseApp.getInstance()
    }.isSuccess

    fun authOrNull(): FirebaseAuth? =
        if (isConfigured()) runCatching { FirebaseAuth.getInstance() }.getOrNull() else null

    fun firestoreOrNull(): FirebaseFirestore? =
        if (isConfigured()) runCatching { FirebaseFirestore.getInstance() }.getOrNull() else null
}
