package com.example.callintentsearch

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log

class ContactSearchHelper(private val contentResolver: ContentResolver) {

    data class ContactInfo(
        val displayName: String,
        val phoneNumbers: List<String>,
        val emailAddresses: List<String>
    )

    /**
     * Search for a contact by name using the device's Contacts Provider.
     * Returns the first best match.
     */
    fun searchContactByName(name: String): ContactInfo? {
        val normalizedName = name.trim().lowercase()
        val contactUri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(name))

        var cursor: Cursor? = null
        try {
            cursor = contentResolver.query(
                contactUri,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                null,
                null,
                null
            )

            cursor?.use {
                if (it.moveToFirst()) {
                    val contactId = it.getString(0)
                    val displayName = it.getString(1)
                    val phoneNumbers = getPhoneNumbers(contactId)
                    val emailAddresses = getEmailAddresses(contactId)
                    return ContactInfo(displayName, phoneNumbers, emailAddresses)
                }
            }
        } catch (e: Exception) {
            Log.e("ContactSearchHelper", "Error searching contact: ${e.message}", e)
        } finally {
            cursor?.close()
        }
        return null
    }

    private fun getPhoneNumbers(contactId: String): List<String> {
        val phones = mutableListOf<String>()
        val phoneCursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(contactId),
            null
        )
        phoneCursor?.use {
            while (it.moveToNext()) {
                it.getString(0)?.let { number -> phones.add(number) }
            }
        }
        return phones
    }

    private fun getEmailAddresses(contactId: String): List<String> {
        val emails = mutableListOf<String>()
        val emailCursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
            arrayOf(contactId),
            null
        )
        emailCursor?.use {
            while (it.moveToNext()) {
                it.getString(0)?.let { email -> emails.add(email) }
            }
        }
        return emails
    }
}