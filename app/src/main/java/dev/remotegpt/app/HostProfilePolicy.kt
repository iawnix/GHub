package dev.remotegpt.app

import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.Credential
import dev.remotegpt.client.HostProfile

/** Checks for SSH profile edits and the credentials each endpoint may keep. */
internal object HostProfilePolicy {
    /** Restores keep the host ID but can replace any credential ID, including a single jump. */
    fun matchesEditor(id: String, opened: HostProfile?, current: HostProfile?): Boolean =
        if (opened == null) current == null else opened.id == id && current == opened

    fun scrubCredential(auth: AuthKind, secret: Credential): Credential = when (auth) {
        AuthKind.PASSWORD -> Credential(password = secret.password)
        AuthKind.PRIVATE_KEY -> Credential(privateKey = secret.privateKey, passphrase = secret.passphrase)
        AuthKind.INTERACTIVE -> Credential()
    }

    fun isEmpty(secret: Credential): Boolean =
        secret.privateKey.isBlank() && secret.password.isBlank() && secret.passphrase.isBlank()

    fun shouldRemoveSecret(auth: AuthKind, secret: Credential): Boolean =
        auth == AuthKind.INTERACTIVE || isEmpty(scrubCredential(auth, secret))
}
