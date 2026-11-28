package com.stepstack.app.data

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.stepstack.app.R

/**
 * Shows the Google account sheet and returns a fresh ID token, or null if the user cancelled.
 * Used to re-authenticate Google users before a sensitive action such as deleting the account.
 */
suspend fun requestGoogleIdToken(context: Context): String? {
    val option = GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(false)
        .setServerClientId(context.getString(R.string.default_web_client_id))
        .build()
    val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
    return try {
        val credential = CredentialManager.create(context).getCredential(context, request).credential
        if (credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            GoogleIdTokenCredential.createFrom(credential.data).idToken
        } else null
    } catch (e: androidx.credentials.exceptions.GetCredentialException) {
        // Cancelled, no Google account on the device, or a misconfigured client id.
        null
    } catch (e: com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException) {
        null
    }
}
