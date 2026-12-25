"use strict";
// Name before every emoji; the name also works as :name: in a message.
var EMOJI = [
  ["Faces", "grin 😀 smile 😃 happy 😄 laugh 😆 sweat_smile 😅 joy 😂 rofl 🤣 blush 😊 innocent 😇 slight_smile 🙂 upside_down 🙃 wink 😉 relieved 😌 heart_eyes 😍 in_love 🥰 kiss 😘 yum 😋 tongue 😛 crazy 🤪 stuck_out_tongue 😜 money 🤑 hug 🤗 giggle 🤭 shush 🤫 thinking 🤔 zipper 🤐 raised_eyebrow 🤨 neutral 😐 expressionless 😑 smirk 😏 unamused 😒 eye_roll 🙄 grimace 😬 lying 🤥 pensive 😔 sleepy 😪 drool 🤤 sleep 😴 mask 😷 sick 🤒 nausea 🤢 vomit 🤮 sneeze 🤧 hot 🥵 cold 🥶 dizzy 😵 mind_blown 🤯 cowboy 🤠 party 🥳 cool 😎 nerd 🤓 monocle 🧐 confused 😕 worried 😟 frown 🙁 open_mouth 😮 astonished 😲 flushed 😳 pleading 🥺 fearful 😨 anxious 😰 cry 😢 sob 😭 scream 😱 disappointed 😞 tired 😫 yawn 🥱 triumph 😤 angry 😠 rage 😡 swear 🤬 devil 😈 skull 💀 poop 💩 clown 🤡 ghost 👻 alien 👽 robot 🤖"],
  ["Hands and people", "thumbsup 👍 thumbsdown 👎 ok_hand 👌 victory ✌️ crossed_fingers 🤞 rock 🤘 call_me 🤙 point_left 👈 point_right 👉 point_up 👆 point_down 👇 hand ✋ wave 👋 clap 👏 raised_hands 🙌 open_hands 👐 pray 🙏 handshake 🤝 fist ✊ punch 👊 muscle 💪 writing ✍️ eyes 👀 brain 🧠 shrug 🤷 facepalm 🤦 raising_hand 🙋 bow 🙇 dance 💃 run 🏃 baby 👶 ninja 🥷 technologist 🧑‍💻"],
  ["Hearts and signs", "heart ❤️ orange_heart 🧡 yellow_heart 💛 green_heart 💚 blue_heart 💙 purple_heart 💜 black_heart 🖤 broken_heart 💔 sparkling_heart 💖 hundred 💯 fire 🔥 sparkles ✨ star ⭐ boom 💥 sweat_drops 💦 dash 💨 zzz 💤 speech 💬 check ✅ x ❌ question ❓ exclamation ❗ warning ⚠️ no_entry ⛔ recycle ♻️ plus ➕ arrow_right ➡️ arrow_left ⬅️ arrow_up ⬆️ arrow_down ⬇️ red_circle 🔴 green_circle 🟢 yellow_circle 🟡"],
  ["Animals and nature", "dog 🐶 cat 🐱 mouse 🐭 rabbit 🐰 fox 🦊 bear 🐻 panda 🐼 tiger 🐯 lion 🦁 cow 🐮 pig 🐷 frog 🐸 monkey 🐵 see_no_evil 🙈 hear_no_evil 🙉 speak_no_evil 🙊 chicken 🐔 penguin 🐧 duck 🦆 owl 🦉 wolf 🐺 horse 🐴 unicorn 🦄 bee 🐝 bug 🐛 snail 🐌 turtle 🐢 snake 🐍 octopus 🐙 fish 🐟 whale 🐳 shark 🦈 tree 🌳 cactus 🌵 clover 🍀 rose 🌹 sunflower 🌻 sun ☀️ moon 🌙 cloud ☁️ rain 🌧️ rainbow 🌈 snowflake ❄️ snowman ⛄ zap ⚡ ocean 🌊 earth 🌍"],
  ["Food", "apple 🍎 banana 🍌 grapes 🍇 strawberry 🍓 watermelon 🍉 peach 🍑 pineapple 🍍 avocado 🥑 eggplant 🍆 carrot 🥕 corn 🌽 bread 🍞 cheese 🧀 egg 🥚 bacon 🥓 burger 🍔 fries 🍟 pizza 🍕 hotdog 🌭 taco 🌮 burrito 🌯 doener 🥙 salad 🥗 pasta 🍝 ramen 🍜 sushi 🍣 rice 🍚 icecream 🍦 donut 🍩 cookie 🍪 cake 🎂 chocolate 🍫 candy 🍬 popcorn 🍿 coffee ☕ tea 🍵 beer 🍺 cheers 🍻 wine 🍷 cocktail 🍸 juice 🧃"],
  ["Things and games", "tada 🎉 balloon 🎈 gift 🎁 christmas_tree 🎄 fireworks 🎆 trophy 🏆 medal 🥇 soccer ⚽ basketball 🏀 football 🏈 tennis 🎾 dart 🎯 bowling 🎳 game 🎮 joystick 🕹️ dice 🎲 chess ♟️ puzzle 🧩 art 🎨 mic 🎤 headphones 🎧 music 🎵 notes 🎶 guitar 🎸 drum 🥁 movie 🎬 camera 📷 video 📹 tv 📺 phone 📱 computer 💻 desktop 🖥️ keyboard ⌨️ mouse_device 🖱️ disk 💾 battery 🔋 bulb 💡 book 📖 memo 📝 pin 📌 paperclip 📎 folder 📁 calendar 📅 chart 📈 mail ✉️ lock 🔒 unlock 🔓 key 🔑 hammer 🔨 wrench 🔧 gear ⚙️ magnet 🧲 bomb 💣 knife 🔪 shield 🛡️ pill 💊 hourglass ⌛ alarm ⏰ rocket 🚀 airplane ✈️ car 🚗 bike 🚲 train 🚆 ship 🚢 house 🏠 tent ⛺ crown 👑 gem 💎 money_bag 💰 package 📦 trash 🗑️"]
];
var EMOJI_BY_NAME = {};
EMOJI.forEach(function (group) {
  var parts = group[1].split(" ");
  group[1] = [];
  for (var i = 0; i < parts.length; i += 2) {
    group[1].push([parts[i], parts[i + 1]]);
    EMOJI_BY_NAME[parts[i]] = parts[i + 1];
  }
});
var SMILEYS = { ":)": "🙂", ":-)": "🙂", ":(": "🙁", ":-(": "🙁", ":D": "😄", ":-D": "😄", ";)": "😉", ";-)": "😉", ":P": "😛", ":-P": "😛", ":p": "😛", ":O": "😮", ":o": "😮", "<3": "❤️", ":'(": "😢", "xD": "😆", "XD": "😆", ":|": "😐", "B)": "😎" };
