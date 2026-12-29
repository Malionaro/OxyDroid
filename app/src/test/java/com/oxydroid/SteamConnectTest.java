package com.oxydroid;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class SteamConnectTest {
    @Test public void takesOnlyThePlainAddress() {
        assertEquals("+connect 100.64.0.7:7777", SteamConnect.address("+connect 100.64.0.7:7777"));
        assertEquals("+connect my-host.example:80", SteamConnect.address("-x +connect my-host.example:80 +password a"));
        assertEquals("+connect [fd7a::1]:7777", SteamConnect.address("+connect [fd7a::1]:7777"));
    }

    @Test public void takesOnlyTheLobby() {
        assertEquals("+connect_lobby 109775241234567890", SteamConnect.lobby("+connect_lobby 109775241234567890 -x"));
        assertNull(SteamConnect.lobby("+connect 10.0.0.1:7777"));
        assertNull(SteamConnect.lobby("+connect_lobby 12;rm"));
    }

    @Test public void refusesEverythingElse() {
        assertNull(SteamConnect.address(""));
        assertNull(SteamConnect.address("+connect_lobby 109775241234567890"));
        assertNull(SteamConnect.address("+connect 10.0.0.1"));
        assertNull(SteamConnect.address("+connect 10.0.0.1:0"));
        assertNull(SteamConnect.address("+connect 10.0.0.1:70000"));
        assertNull(SteamConnect.address("+connect 10.0.0.1:77;rm"));
    }
}
