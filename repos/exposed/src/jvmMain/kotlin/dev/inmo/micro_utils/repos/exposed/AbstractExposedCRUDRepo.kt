package dev.inmo.micro_utils.repos.exposed

import dev.inmo.micro_utils.repos.CRUDRepo
import kotlinx.coroutines.channels.BufferOverflow

/**
 * Combines the transactional reads and writes of [AbstractExposedWriteCRUDRepo] as a [CRUDRepo].
 * Subclasses supply the database, column definitions, ID predicates and conversions between inputs,
 * statements and rows. Initialize the table after declaring its columns, for example with [initTable].
 *
 * @param flowsChannelsSize Extra buffer capacity for each change flow, in addition to replay.
 * @param tableName SQL table name. An empty name lets Exposed derive it from the class.
 * @param replyCacheInFlows Number of recent events each flow replays to new collectors.
 * @param onBufferOverflowBehaviour Policy for a full flow buffer when collectors fall behind.
 */
abstract class AbstractExposedCRUDRepo<ObjectType, IdType, InputValueType>(
    flowsChannelsSize: Int = 0,
    tableName: String = "",
    replyCacheInFlows: Int = 0,
    onBufferOverflowBehaviour: BufferOverflow = BufferOverflow.SUSPEND
) :
    AbstractExposedWriteCRUDRepo<ObjectType, IdType, InputValueType>(
        flowsChannelsSize,
        tableName,
        replyCacheInFlows,
        onBufferOverflowBehaviour
    ),
    ExposedCRUDRepo<ObjectType, IdType>,
    CRUDRepo<ObjectType, IdType, InputValueType>
