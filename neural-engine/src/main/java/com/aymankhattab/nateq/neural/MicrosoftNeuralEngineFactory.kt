package com.aymankhattab.nateq.neural

import android.content.Context
import androidx.annotation.Keep
import com.aymankhattab.nateq.core.audio.enginehost.HostEngineSession
import com.aymankhattab.nateq.core.audio.providers.NeuralEngineSessionFactory

@Keep
class MicrosoftNeuralEngineFactory : NeuralEngineSessionFactory {
    override fun createSession(context: Context): HostEngineSession {
        return MicrosoftHostSession(context)
    }
}
