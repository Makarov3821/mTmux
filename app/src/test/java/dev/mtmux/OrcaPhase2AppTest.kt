package dev.mtmux

import org.junit.Assert.*
import org.junit.Test

class OrcaPhase2AppTest {
    @Test fun orcaRecentTaskMatchesIndependentlyOfTmuxPath() {
        val profile = ServerProfile(
            id = "p-orca",
            name = "gpu-1",
            host = "10.0.0.10",
            port = 22,
            user = "dev",
            path = "tmux",
            keyAuthentication = true,
            enableTmux = true,
            enableOrca = true
        )
        val task = RecentTask(
            profileId = profile.id,
            host = profile.host,
            port = profile.port,
            user = profile.user,
            path = profile.path,
            hostKey = "SHA256:abc",
            identity = null,
            sessionName = "codex",
            windowName = "repo · main",
            route = profile.routeContext(),
            backend = "orca",
            orcaRuntimeId = "rt-1",
            orcaHandle = "term_1",
            orcaIncarnationId = "inc-1",
            orcaWorktreePath = "/home/dev/repo"
        )
        assertTrue(task.isOrca)
        assertNull(task.binding)

        val selection = TaskConnection(profile, task)
        // Changing tmux path, alias, or auth method must NOT invalidate Orca reconnection.
        val updated = profile.copy(name = "gpu-1-renamed", path = "/usr/local/bin/tmux", keyAuthentication = false)
        assertTrue(task.matches(updated))
        assertTrue(selection.matches(updated))

        // Changing host, port, user, or profile id MUST reject reconnection.
        for (changed in listOf(
            profile.copy(id = "other"),
            profile.copy(host = "10.0.0.11"),
            profile.copy(port = 2222),
            profile.copy(user = "other")
        )) {
            assertFalse(task.matches(changed))
            assertFalse(selection.matches(changed))
        }
    }

    @Test fun tmuxRecentTaskStillRequiresMatchingTmuxPath() {
        val profile = ServerProfile(
            id = "p-tmux",
            name = "box",
            host = "10.0.0.1",
            port = 22,
            user = "u",
            path = "tmux",
            keyAuthentication = false
        )
        val task = RecentTask(
            profileId = profile.id,
            host = profile.host,
            port = profile.port,
            user = profile.user,
            path = profile.path,
            hostKey = "SHA256:xyz",
            identity = "1:2:\$1:@1:%1:3",
            sessionName = "main",
            windowName = "bash"
        )
        assertFalse(task.isOrca)
        assertNotNull(task.binding)
        assertFalse(task.matches(profile.copy(path = "/opt/bin/tmux")))
        assertFalse(TaskConnection(profile, task).matches(profile.copy(path = "/opt/bin/tmux")))
    }
}
