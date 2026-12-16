/*
 * %CopyrightBegin%
 *
 * Copyright Ericsson AB 2000-2021. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * %CopyrightEnd%
 */
package com.ericsson.otp.erlang;

import java.util.HashMap;
import java.util.Map;

// package scope
/*
 * Set of links keyed by the unordered pair (local, remote). Lookups are O(1):
 * every link operation on a connection runs under the connection monitor, so a
 * linear scan here stalls all traffic to the peer when the table is large.
 */
class Links {
    private final Map<Link, Link> links;
    private int active;

    Links() {
        this(10);
    }

    Links(final int initialSize) {
        links = new HashMap<>(Math.max(16, initialSize * 2));
        active = 0;
    }

    // Try add link and return if it was added or not...
    // If already existing it will not be added again.
    // If force is true it is added even if it is
    // currently unlinking; otherwise not.
    synchronized boolean addLink(final OtpErlangPid local,
                                 final OtpErlangPid remote,
                                 final boolean force) {
        final Link key = new Link(local, remote);
        final Link existing = links.get(key);
        if (existing != null) {
            if (existing.getUnlinking() != 0 && force) {
                existing.setUnlinking(0);
                active++;
                return true;
            }
            return false;
        }
        links.put(key, key);
        active++;
        return true;
    }

    // Try remove link and return whether it was active or not...
    synchronized boolean removeLink(final OtpErlangPid local,
                                    final OtpErlangPid remote) {
        final Link removed = links.remove(new Link(local, remote));
        if (removed != null && removed.getUnlinking() == 0) {
            active--;
            return true;
        }
        return false;
    }

    // Try remove active link and return whether it was removed or not...
    synchronized boolean removeActiveLink(final OtpErlangPid local,
                                          final OtpErlangPid remote) {
        final Link key = new Link(local, remote);
        final Link existing = links.get(key);
        if (existing == null || existing.getUnlinking() != 0) {
            return false;
        }
        links.remove(key);
        active--;
        return true;
    }

    // Remove link if unlink_id match and return whether it was removed or not...
    synchronized boolean removeUnlinkingLink(final OtpErlangPid local,
                                             final OtpErlangPid remote,
                                             final long unlink_id) {
        if (unlink_id == 0) {
            return false;
        }
        final Link key = new Link(local, remote);
        final Link existing = links.get(key);
        if (existing == null || existing.getUnlinking() != unlink_id) {
            return false;
        }
        links.remove(key);
        return true;
    }

    synchronized boolean setUnlinking(final OtpErlangPid local,
                                      final OtpErlangPid remote,
                                      final long unlink_id) {
        if (unlink_id == 0) {
            return false;
        }
        final Link existing = links.get(new Link(local, remote));
        if (existing != null && existing.getUnlinking() == 0) {
            existing.setUnlinking(unlink_id);
            active--;
            return true;
        }
        return false;
    }

    // number of entries, including those waiting for an unlink ack
    synchronized int size() {
        return links.size();
    }

    synchronized OtpErlangPid[] remotePids() {
        OtpErlangPid[] ret = null;
        if (active != 0) {
            int a = 0;
            ret = new OtpErlangPid[active];
            for (final Link l : links.values()) {
                if (l.getUnlinking() == 0) {
                    ret[a++] = l.remote();
                }
            }
        }
        return ret;
    }

    /* clears the link table, returns a copy */
    synchronized Link[] clearLinks() {
        Link[] ret = null;
        if (!links.isEmpty()) {
            ret = links.values().toArray(new Link[0]);
            links.clear();
            active = 0;
        }
        return ret;
    }

}
