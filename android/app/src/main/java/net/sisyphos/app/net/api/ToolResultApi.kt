package net.sisyphos.app.net.api

/** The two calls the proposal coordinator makes; an interface so its tests need no server. */
interface ToolResultApi {
    suspend fun postToolResult(runId: String, request: ToolResultRequest): ToolResultResponse
    suspend fun run(id: String): RunDto
}
