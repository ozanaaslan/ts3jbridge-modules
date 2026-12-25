package com.github.ozanaaslan.ts3jbridge.video;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PresenceTest {

    private final Map<Person, Presence> all = new LinkedHashMap<>();
    private final List<String> sent = new ArrayList<>();

    private Person person(int id) {
        Person me = new Person(1, id, "s=/u" + id + "=", "P" + id);
        all.put(me, new Presence(new Presence.World() {
            @Override
            public void toChannel(String text) {
                sent.add(id + ">all " + text);
                all.forEach((p, x) -> {
                    if (!p.equals(me)) {
                        x.received(me, text);
                    }
                });
            }

            @Override
            public void to(Person who, String text) {
                sent.add(id + ">" + who.id() + " " + text);
                if (all.containsKey(who)) {
                    all.get(who).received(me, text);
                }
            }

            @Override
            public void changed() {}
        }));
        return me;
    }

    private void look(Person who, Presence.Status own, Person... may) {
        List<Person> others = all.keySet().stream().filter(p -> !p.equals(who)).toList();
        all.get(who).look("channel", others, List.of(may), own);
    }

    @Test
    void onlyThoseWhoMayWatchHearOfIt() {
        Person a = person(1);
        Person b = person(2);
        Person c = person(3);
        look(a, null);
        look(b, null);
        look(c, null);
        Presence.Status s = new Presence.Status("SCREEN", Set.of(2));
        look(a, s, b);
        assertEquals(Map.of(a, s), all.get(b).streams());
        assertTrue(all.get(c).streams().isEmpty());
        sent.clear();
        look(a, s, b); // nothing new, nothing sent
        assertTrue(sent.isEmpty(), sent.toString());

        Person d = person(4); // comes later
        look(d, null);
        look(a, s, b, d);
        assertEquals(s, all.get(d).streams().get(a));

        look(a, s, d); // b may not watch any more
        assertTrue(all.get(b).streams().isEmpty());
        look(a, null);
        assertTrue(all.get(d).streams().isEmpty());
    }

    @Test
    void whatWasLostIsSaidAgain() {
        Person a = person(1);
        Person b = person(2);
        look(b, null);
        Presence.Status s = new Presence.Status("SCREEN", Set.of());
        look(a, s, b);
        all.get(b).received(a, "off"); // as if it had never come
        for (int i = 0; i < 16; i++) {
            look(a, s, b);
        }
        assertEquals(Map.of(a, s), all.get(b).streams());
        look(a, null);
        all.get(b).received(a, "on|SCREEN|"); // as if the end had been lost
        for (int i = 0; i < 6; i++) {
            look(a, null);
        }
        assertTrue(all.get(b).streams().isEmpty());
        sent.clear();
        for (int i = 0; i < 40; i++) {
            look(b, null);
        }
        assertTrue(sent.size() <= 4, sent.toString()); // and otherwise it is quiet
    }

    @Test
    void whoLeavesIsForgotten() {
        Person a = person(1);
        Person b = person(2);
        look(b, null);
        all.get(b).received(a, "on|CAMERA|");
        assertEquals(1, all.get(b).streams().size());
        all.get(b).look("channel", List.of(), List.of(), null);
        assertTrue(all.get(b).streams().isEmpty());
    }

    @Test
    void nonsenseIsIgnored() {
        for (String s : List.of("on|SCREEN", "on|X|1", "on|SCREEN|1,", "on|SCREEN|-1", "on|SCREEN|9999999999", "", "on|SCREEN|" + "1,".repeat(300) + "1")) {
            assertNull(Presence.Status.read(s), s);
        }
        assertEquals("on|SCREEN|3,7", Presence.Status.read("on|SCREEN|7,3,7").toString());
    }

    @Test
    void tones() {
        Set<Object> mine = Set.of(1);
        assertEquals(Tones.CAME, Tones.pick(mine, mine, Set.of(), Set.of("2 on 1"), mine));
        assertEquals(Tones.WENT, Tones.pick(mine, mine, Set.of("2 on 1"), Set.of(), mine));
        assertEquals(Tones.ENDED, Tones.pick(mine, Set.of(), Set.of("2 on 1"), Set.of(), Set.of()));
        assertEquals(Tones.WENT, Tones.pick(mine, Set.of(), Set.of("2 on 1"), Set.of(), mine)); // only stopped watching
        assertNull(Tones.pick(mine, mine, Set.of("2 on 1"), Set.of("2 on 1"), mine));
        assertEquals("RIFF", new String(Tones.ENDED.wave(), 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
    }
}
