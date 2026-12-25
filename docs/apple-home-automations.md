<p align="right"><b>English</b> · <a href="apple-home-automations.tr.md">Türkçe</a></p>

# Apple Home automations

Set up automations in the Home app to tell Taulu about light and outlet changes and the HomePod's temperature and humidity readings. The home hub (HomePod or Apple TV) runs the automations; your phone doesn't need to be on.

## Before you start

- `TV_ADDRESS`: the TV box's fixed IP address on your local network. Reserve it in your router.
- `KEY`: the `pushKey` value the app generates randomly at first launch. It is shown on the TV under Settings (Ayarlar).
- Test: `http://TV_ADDRESS:8787/api/home/ping?k=KEY` should return `{"ok":true}`.

> Don't commit the key or real addresses to the repository. Don't expose port 8787 to the internet; the server is designed for your home network only.

## Lights and outlets

1. Home app → **Automation** → **+** → **An Accessory is Controlled**.
2. Pick the accessory and choose **Turns On** or **Turns Off**.
3. At the bottom, choose **Convert to Shortcut**, add the **Get Contents of URL** action and paste the address.

| Accessory | Trigger | URL |
|---|---|---|
| Desk lamp | Turns on | `http://TV_ADDRESS:8787/api/home/device?k=KEY&id=masa&name=Desk&room=Salon&type=light&on=1` |
| Desk lamp | Turns off | `http://TV_ADDRESS:8787/api/home/device?k=KEY&id=masa&name=Desk&room=Salon&type=light&on=0` |
| Floor lamp | Turns on | `http://TV_ADDRESS:8787/api/home/device?k=KEY&id=lambader&name=Floor%20lamp&room=Salon&type=light&on=1` |
| Floor lamp | Turns off | `http://TV_ADDRESS:8787/api/home/device?k=KEY&id=lambader&name=Floor%20lamp&room=Salon&type=light&on=0` |
| Outlet | Turns on | `http://TV_ADDRESS:8787/api/home/device?k=KEY&id=priz&name=Outlet&room=Salon&type=outlet&on=1` |
| Outlet | Turns off | `http://TV_ADDRESS:8787/api/home/device?k=KEY&id=priz&name=Outlet&room=Salon&type=outlet&on=0` |

Keep these light `id` values as they are, because the living room scene looks for them: `salon` (ceiling light), `lambader` (floor lamp) and `masa` (desk lamp). `name` can be anything.

Spaces and non-ASCII characters in names must be URL-encoded: space → `%20`, `ı` → `%C4%B1`. For lights you can add an optional `brightness=80`.

## Temperature and humidity

Use **A Time of Day Occurs** as the trigger; a few times a day is enough. The shortcut has three actions:

1. The Home action that reads an accessory's state → HomePod temperature.
2. The same action → HomePod humidity.
3. **Get Contents of URL** → `http://TV_ADDRESS:8787/api/home/indoor?k=KEY&temp=[result 1]&humidity=[result 2]`

Numbers may arrive with a decimal comma, such as `24,0`.

## Leaving and returning home (experimental)

The `/api/home/presence?k=KEY&state=away|home` endpoint tries to put the TV on standby and wake it when you return. It returns 503 when the accessibility service is off. Some Android 9 boxes don't receive network requests while asleep, so try it on your own device before relying on it.

## Check that it works

- Turn a light on or off: a short notice appears on the TV.
- The last 50 requests received: `http://TV_ADDRESS:8787/api/home/log?k=KEY`
