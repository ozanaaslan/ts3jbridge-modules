package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.ui.Badge;
import com.github.ozanaaslan.ts3jbridge.direct.Circle;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.util.List;

/** Where videos are shared: the channel of the user on a TeamSpeak server, or on a Shadow server. */
interface Place {

    /** Of the server; less than 0 for Shadow. */
    long id();

    long channel();

    /** The number of the user there. */
    int me();

    /** Who else is in the channel. */
    List<Person> others();

    Circle circle(String kind);

    /** Short messages about who shares and watches, see {@link Presence}. */
    void toChannel(String text);

    void to(Person who, String text);

    /** Behind the name in the tree. */
    Badge badge(int id);

    void play(Tones tone);

    /** The most kbit/s that the user may send, all together. */
    int most();

    /** Tells the user something. */
    void say(String text);
}
