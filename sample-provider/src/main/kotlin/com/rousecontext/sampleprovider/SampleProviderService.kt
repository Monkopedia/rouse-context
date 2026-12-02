package com.rousecontext.sampleprovider

import android.os.Process
import com.rousecontext.provider.McpProviderService
import io.modelcontextprotocol.kotlin.sdk.server.Server

/** The sample's provider service: everything but the tools comes from `:provider`. */
class SampleProviderService : McpProviderService() {
    override fun createServer(): Server = SampleProviderServer.create(
        SampleTools(crash = { Process.killProcess(Process.myPid()) })
    )
}
