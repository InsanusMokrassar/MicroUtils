package dev.inmo.micro_utils.repos.ktor.client

import io.ktor.util.reflect.typeInfo

/** Response type shared by all repository membership checks. */
internal val containsTypeInfo = typeInfo<Boolean>()

/** Response type for both repository-wide and per-key counts. */
internal val countTypeInfo = typeInfo<Long>()
