# TV recipes

Using a script or MQTT without Home Assistant? From Herald 0.9.0, choose **Design Studio → TV API** to [generate a TV request](STANDALONE.md#design-a-tv-request). The recipes on this page are for Home Assistant.

[Open TV recipes in Design Studio](https://herald.tbrkr.co/recipes.html) or choose **Configure → Design Studio → TV recipes** on a paired Herald device in Home Assistant. Try the sample TV, change the example entities, then choose **Get setup & YAML**. You can copy a recipe or save a YAML file. Zoom in for a closer look.

Previews and YAML are free. Using YAML doesn’t spend your [Studio import](QUICK_CONTROLS.md#free-import-and-custom-look-policy). Your edits stay in this tab until you reload or leave. Nothing runs on the TV while you edit. Always check the target and actions before enabling an automation.

- For **Automation**, **Test first** or **Follow motion**, create an empty automation. Choose **Edit in YAML**, replace the contents and save.
- For **Show** or **Clear**, use **Developer tools → Actions → YAML mode**. Running an action affects the selected TV.
- For **Dashboard**, add a Manual card and paste the code.

<a id="cinema"></a>

## Cinema starter

[Preview Cinema](https://herald.tbrkr.co/recipes#cinema) in a local, preview-only demo with sample data. Start playback in the sample, trigger a laundry reminder and ring the bell. The doorbell appears silently above the bottom subtitle band. Pause to see the waiting reminder, or let the deadline expire. For a TV with Pro (`0.11.0`, Samsung `0.4.0` or LG `0.2.0` with integration `0.11.0`), [connect a playback source](HOME_ASSISTANT.md#viewing-modes), then copy the setup and actions for your selected TV. On Free, try the immediate silent version.

<a id="controls"></a>

## Quick Controls

[Try a two-control panel](https://herald.tbrkr.co/recipes#controls) in a local, preview-only demo with sample lights. Replace the example lights with yours and set up the current panel by hand under **Configure → Quick Controls**. It uses no Studio import. Open and close it free with the dashboard card. On Pro (`0.11.0`, Samsung `0.4.0` or LG `0.2.0` with integration `0.11.0`), [save panels](QUICK_CONTROLS.md#saved-panels) before using the appearance and panel selection actions.

<a id="watch"></a>

## Three-camera watch

[Rotate three sample images](https://herald.tbrkr.co/recipes#watch) every 15 seconds in a local, preview-only demo. Try the silent 12-second test, pause, step or switch to Free manual browsing. To run the automation with Pro (`0.11.0`, Samsung `0.4.0` or LG `0.2.0` with integration `0.11.0`), create the matching [camera tour](CAMERAS.md#saved-camera-tours) in Home Assistant first and use its exact ID. Camera placeholders in Studio never connect to a camera.

## Reply

[Try I’ll get it](https://herald.tbrkr.co/recipes.html#reply). Pick either room, press both at once or simulate a missing confirmation. **Ring again** starts another visit. The demo alternates which press arrives first and holds the result so you can read it.

- **One TV · Free** shows a check mark when Home Assistant confirms your press.
- **Two TVs · Pro** lets the other room know you’ve got the door. The first press Home Assistant receives wins. Give each TV an area in HA to show its name.

Use a sensor that changes from off to on. Select your Herald notification entities and a camera. Give the view its own ID. Paste the automation in Home Assistant. It shows a muted camera for up to 45 seconds. Nothing plays at the door. For spoken replies, actions or a camera wall, use [One reply across TVs](CAMERAS.md#one-reply-across-tvs) in a doorbell blueprint.

## Remote

[Try Remote Studio](https://herald.tbrkr.co/recipes.html#remote). Press, hold or double-press the red key. The separate gesture buttons also work with a keyboard. The example shows what each gesture can request. It doesn’t check which buttons your TV receives.

1. Install the [Remote shortcut edition](SETUP.md#remote-keys), or the [Herald Remote Keys add-on](SETUP.md#herald-remote-keys-add-on) on Standard or Google Play, and enable the shortcut. On the TV, go to **Remote → Remote keys → Test a button**. Android reserves some buttons. Use a spare one.
2. Choose **Add key**, press it within 20 seconds and match the assignments shown under **Set it up**. A learned key normally replaces its old action. Check **Also do the normal action** if needed. Double press adds about 300 ms to a single press. The hold interval depends on Android.
3. **Free** includes one TV shortcut. Try **Open HUD** for your controls or **Focus monitor** for a parked camera. No YAML is needed.
4. **Pro** adds multiple gestures and Home Assistant events. Set a camera, scene or script gesture to **Home Assistant** on the TV. Find that key’s event entity on the Herald device in HA. Enter it in Studio along with the other entities.
5. Enable **Test first** to check the event in HA Notifications. Disable the test, review the real **Automation** and save it separately. A muted camera opens for 30 seconds or closes on the next matching gesture. Give separate camera toggles different card IDs if you combine recipes.

The automation ignores releases, stale timestamps and repeated states. A double press must have a count of two. The test and automation only handle gestures set to Home Assistant.

## Motion

**Start in HA with your own TV.** Open the paired Herald entry and choose **Configure → Design Studio → Camera monitor**. The menu shows the TV’s notification entity, the last reported monitor IDs and the age of that report. **Test connection** asks the TV for a fresh status. An empty report means no monitors at that check. Older receivers may omit this information.

1. Choose **Build monitor YAML**. Enter a new ID and pick two cameras. Leave both sensors empty for **Show** and **Clear**. These actions are Free. Show replaces a view using the same ID.
2. For **Follow motion** on Pro, add one distinct binary sensor per camera in matching order. Import the [Follow motion blueprint](../blueprints/automation/herald/monitor_follow_motion.yaml) into HA as `herald/monitor_follow_motion.yaml`. Leave **Show only during motion** off to switch an open monitor. Turn it on to allow new motion to open a monitor with an unused ID.
3. Choose **Show YAML**. Copy the actions separately into Developer tools. If you added sensors, copy the blueprint block into a new automation. Review all three before running anything. Only this TV is selected. The guide opens no streams and saves no settings.

**Try it on a sample TV.**

[Try Follow motion](https://herald.tbrkr.co/recipes.html#motion). Use the notification entity of one paired TV and a unique monitor ID. Enter the two cameras and sensors in matching order. **Swap pairs** moves the sensor with its camera. **Motion 1** and **Motion 2** simulate activity. **Skip quiet time** shows the result when both sensors stay off.

- **Switch an open monitor**. Start with **Show**. The **Dashboard** card offers Show, Focus and Clear on the same TV. These manual controls are Free. Add **Follow motion** with Pro to switch the open monitor and return to camera 1 after the quiet time. Clearing it keeps it closed. Run Show again to resume.
- **Show only during motion**. Save **Follow motion** on its own. With Pro, new motion opens the matching monitor. It closes after both sensors are quiet for 10 to 3,600 seconds. HA renews it while a sensor is active. If HA stops renewing, the TV closes it after the quiet time plus 90 seconds. **Clear** dismisses it until new motion. Disable the automation to stop it.

Use one automation per managed monitor ID. Don’t use **Show** with a managed ID. If you change the order, update the matching actions and automation together. [Test connection](HOME_ASSISTANT.md#test-the-tv-connection) checks the TV. A missing monitor can also mean the ID is wrong or the view was closed. Check the automation trace for the result. A missing notification entity never selects every TV.

For more cameras, use the [Follow motion blueprint](../blueprints/automation/herald/monitor_follow_motion.yaml).

## Live

[Try Live Looks](https://herald.tbrkr.co/recipes.html#live). Use a binary sensor where on means open. Give each reminder its own chip ID. Change the messages, icon colors and screen position, then drag the time slider. Choose a delay of 1 to 60 minutes.

The first message appears when the door opens. The second replaces it after the delay. Closing the door or receiving an unknown or unavailable state clears the chip. The automation checks again at HA startup and automation reload. While the door is open, HA refreshes the chip every two minutes. If updates stop, the last one expires after 165 seconds.

Both stages are Free. **Gradient** adds a Pro surface on the TV. **Use the Free finish** keeps the same reminder with a solid background.
