package com.gavinsilas.messagehub.agent

import android.net.Uri
import androidx.core.net.toUri

val ImagePart.uri: Uri get() = "content://mms/part/$id".toUri()
