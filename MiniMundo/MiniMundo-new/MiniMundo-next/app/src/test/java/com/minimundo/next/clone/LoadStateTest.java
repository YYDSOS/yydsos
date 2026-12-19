package com.minimundo.next.clone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** LoadState 编解码与容错。 */
public class LoadStateTest {

    @Test
    public void encodeDecodeRoundtrip() {
        String[] st = LoadState.decode(
                LoadState.encode("com.a.b", true, "load: ClassNotFoundException"));
        assertEquals("com.a.b", st[0]);
        assertEquals("1", st[1]);
        assertEquals("load: ClassNotFoundException", st[2]);
    }

    @Test
    public void successStateEncodesZero() {
        String[] st = LoadState.decode(LoadState.encode("com.a.b", false, null));
        assertEquals("com.a.b", st[0]);
        assertEquals("0", st[1]);
        assertNull(st[2]);
    }

    @Test
    public void messageNewlinesFolded() {
        String[] st = LoadState.decode(LoadState.encode("com.a.b", true,
                "line1\nline2\r\nline3"));
        assertEquals("line1 line2 line3", st[2]);
    }

    @Test
    public void malformedInputTolerated() {
        String[] st = LoadState.decode("");
        assertNull(st[0]);
        assertEquals("0", st[1]);
        assertNull(st[2]);

        String[] st2 = LoadState.decode("junk");
        assertEquals("junk", st2[0]);
        assertEquals("0", st2[1]);
        assertNull(st2[2]);

        String[] st3 = LoadState.decode(null);
        assertEquals("0", st3[1]);
    }
}
