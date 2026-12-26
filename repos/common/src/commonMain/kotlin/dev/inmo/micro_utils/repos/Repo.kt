package dev.inmo.micro_utils.repos

/**
 * Marks a repository so generic code can accept any storage model. The read and write interfaces
 * define the operations available to callers. Implementing [Repo] alone imposes no requirements
 * on persistence, transaction boundaries or synchronization.
 */
interface Repo
