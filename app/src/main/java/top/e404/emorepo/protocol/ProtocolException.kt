package top.e404.emorepo.protocol

open class ProtocolException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)
