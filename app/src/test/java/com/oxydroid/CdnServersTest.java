package com.oxydroid;

import static org.junit.Assert.*;

import org.junit.Test;

import java.net.ConnectException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import in.dragonbra.javasteam.steam.cdn.Server;

public class CdnServersTest {
    private static Server https(String host) { return Server.fromHostAndPort(host, 443); }
    private static Server http(String host) { return Server.fromHostAndPort(host, 80); }

    private static Set<String> asked(CdnServers s, int times) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i < times; i++) out.add(CdnServers.host(s.next(0)));
        return out;
    }
    private static Set<String> set(String... s) { return new HashSet<>(Arrays.asList(s)); }

    @Test public void outsideChinaOnlyHttpsIsUsed() {
        CdnServers s = new CdnServers(c -> null, Arrays.asList(http("alibaba"), https("a"), https("b")));
        assertEquals(set("a", "b"), asked(s, 20));
    }

    @Test public void inChinaTheHttpServersComeFirst() {
        CdnServers s = new CdnServers(c -> null,
                Arrays.asList(https("google"), http("dl.steam.clngaa.com"), http("alibaba")));
        assertEquals(set("dl.steam.clngaa.com", "alibaba"), asked(s, 20));
    }

    @Test public void onlyHttpServersAreUsedAtOnce() {
        CdnServers s = new CdnServers(c -> null, Arrays.asList(http("x"), http("y")));
        assertEquals(set("x", "y"), asked(s, 20));
    }

    @Test public void unreachableHttpsGivesWayToHttp() {
        CdnServers s = new CdnServers(c -> null, Arrays.asList(https("a"), https("b"), http("h")));
        for (int i = 0; i < 2; i++) { s.failed(https("a"), new ConnectException()); s.failed(https("b"), new ConnectException()); }
        assertEquals(set("h"), asked(s, 20));
    }

    @Test public void aServerThatAnswersAgainIsNotRested() {
        CdnServers s = new CdnServers(c -> null, Arrays.asList(https("a"), https("b")));
        s.failed(https("a"), new Exception("503"));
        s.failed(https("a"), new Exception("503"));
        s.succeeded(https("a"));
        s.failed(https("a"), new Exception("503"));
        assertEquals(set("a", "b"), asked(s, 20));
    }

    @Test public void otherRegionsJoinOnceWhenAllFail() {
        List<Integer> cells = new ArrayList<>();
        CdnServers s = new CdnServers(c -> { cells.add(c); return Arrays.asList(https("a"), https("far" + c)); },
                Arrays.asList(https("a")));
        for (int i = 0; i < 2; i++) s.failed(https("a"), new ConnectException());
        Set<String> got = asked(s, 30);
        assertFalse(got.contains("a"));
        assertEquals(12, got.size());
        assertEquals(12, cells.size());
    }

    @Test public void everythingFailingStillGivesAServer() {
        CdnServers s = new CdnServers(c -> null, Arrays.asList(https("a")));
        for (int i = 0; i < 5; i++) s.failed(https("a"), new ConnectException());
        assertEquals("a", CdnServers.host(s.next(29)));
    }

    @Test public void manifestTurnsToHttpAfterFourFailures() throws Exception {
        List<Server> all = new ArrayList<>();
        for (int i = 0; i < 19; i++) all.add(https("s" + i));
        all.add(http("h"));
        List<String> asked = new ArrayList<>();
        String got = new CdnServers(c -> null, all).firstAnswer("manifest", () -> true, srv -> {
            asked.add(CdnServers.host(srv));
            if (srv.getProtocol() == Server.ConnectionProtocol.HTTPS) throw new ConnectException();
            return "ok";
        });
        assertEquals("ok", got);
        assertEquals(5, asked.size());
    }

    @Test public void manifestGivesUpWithTheLastError() {
        try {
            new CdnServers(c -> null, Arrays.asList(https("a"), http("h")))
                    .firstAnswer("manifest", () -> true, srv -> { throw new ConnectException(CdnServers.host(srv)); });
            fail();
        } catch (Exception e) {
            assertEquals("h", e.getMessage());
        }
    }
}
