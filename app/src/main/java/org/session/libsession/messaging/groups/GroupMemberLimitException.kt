package org.session.libsession.messaging.groups

/**
 * Thrown when adding members would take a group past its member limit. Nothing is added.
 *
 * @param limit The group's member limit.
 */
class GroupMemberLimitException(val limit: Int) :
    IllegalStateException("Adding these members would go past the group's limit of $limit")
