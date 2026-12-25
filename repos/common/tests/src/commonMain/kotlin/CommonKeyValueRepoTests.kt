package dev.inmo.micro_utils.repos.common.tests

/** Default string inputs for maps, caches, database tables and HTTP clients. */
abstract class CommonKeyValueRepoTests : KeyValueRepoTests<String>() {
    /** Store the example text without conversion. */
    override fun value(text: String): String = text
}
