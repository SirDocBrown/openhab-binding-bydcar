# BYD Car Binding

This binding reads telemetry from a BYD car linked to a German BYD account.
Available telemetry and commands depend on the model, equipment and cloud account.
Optional PIN-protected commands control supported vehicle functions.
It connects directly to the European BYD cloud over HTTPS.
The Java bundle includes its protocol codec and runs inside openHAB.

## Tested vehicles and limitations

| Model | Status |
| --- | --- |
| BYD ATTO 3 (EU, German account) | Tested: telemetry and remote commands |
| Other BYD models | Untested. Login and core values (battery, range, odometer) are expected to work because they use the same cloud API. Doors, windows, tire pressure, charging schedule and commands may be missing or report `UNDEF`. |

Cars shared through **Family and friends** can be selected with a German guest account. The owner controls guest permissions in the BYD app. Shared access does not guarantee live data or permission to use remote commands.

Reports for other models are welcome as a GitHub issue. Please include the model, model year and which channels and commands work.

This binding uses the undocumented BYD app cloud API and is not affiliated with or endorsed by BYD.
BYD can change the API at any time, which may stop the binding until it is updated.

Remote commands such as `UNLOCK` and `START_CLIMATE` act on the real vehicle. Enable them only if your openHAB system is trusted, and review rules that send commands automatically.

## Compatibility

The binding targets Java 21 and is built against the openHAB Add-ons 5.2.x branch. The same JAR supports openHAB 5.2.x and 5.3.x.

## Installation

1. Download the [binding JAR](dist/org.openhab.binding.bydvehicle-5.2.x-20261130-3.jar?raw=true) and copy it to the openHAB `addons` folder. On a Docker or QNAP installation, use the host folder mounted at `/openhab/addons`.
1. Open **Settings → Things → + → BYD Car → BYD Car**.
1. Enter the email address and password you use in the German BYD app. Leave **Vehicle Identification Number** empty if the account contains exactly one vehicle.
1. Wait for the Thing to become **ONLINE**, open its **Channels** tab and link Items. Compare the battery level and the last vehicle report with the app.

### Updating an existing Thing

Remove the previous BYD binding JAR from the add-ons folder before copying the new JAR. Keep the existing Thing and its Item links.
Existing Thing identifiers remain valid. New Things use the generic BYD Car type.
Once the Thing is online, link the measurements you want.
Remote commands are disabled after upgrading until explicitly enabled in the Thing configuration.

## Supported Things and configuration

Add the `car` Thing manually. The binding uses the authenticated account's vehicle list to select the car.
The supported account type is an email/password account registered in Germany, either as the owner or as a guest with access to the selected car.

| Parameter | Required | Meaning |
| --- | --- | --- |
| `email` | Yes | BYD account email |
| `password` | Yes | BYD account password |
| `vin` | For multiple vehicles | VIN of the intended car |
| `refreshInterval` | No | Minutes between requests, default 15, minimum 5 |
| `enableControl` | No | Enable vehicle commands, default false |
| `controlPin` | For control | Six-digit operation PIN from the BYD app, entered locally in the Thing settings |
| `climateTemperature` | No | HVAC start target in °C, 15–31, default 21 |
| `climateDuration` | No | HVAC run duration in minutes, 10–30 in steps of five, default 15 |

## Channels

| Channel | Item type | Meaning |
| --- | --- | --- |
| `battery` | Number:Dimensionless | Traction battery state of charge, in percent |
| `range` | Number:Length | Estimated electric range, in kilometres |
| `odometer` | Number:Length | Total distance driven, in kilometres |
| `chargingStatus` | String | `CHARGING`, `NOT_CHARGING`, `SCHEDULED` or `IDLE` |
| `lastReport` | DateTime | Vehicle sample time, when supplied by BYD |
| `<position>Door`, `<position>Window` | Contact | Door or window open/closed at each position |
| `<position>Lock` | Switch | Lock feedback per door, ON means locked |
| `<position>Pressure` | Number:Pressure | Tire pressure with the unit supplied by BYD |
| `trunk` | Contact | Tailgate open/closed |
| `location` | Location | Last available GPS fix |
| `cableConnected` | Switch | Charging connection status from the smart charging endpoint |
| `timeToFull` | Number:Time | Reported hours and minutes remaining, expressed in minutes |
| `scheduleEnabled`, `scheduleStart`, `scheduleEnd`, `scheduleRepeat` | Switch, String, String, String | Simple charge window. End may be `full`. Repeat uses `s` for once, `e` for daily or a list of weekdays (Monday is 0). |
| `remoteCommand` | String | Accepts one of the six explicit commands listed below |
| `commandResult` | String | Most recent command and execution outcome |

Replace `<position>` with `leftFront`, `rightFront`, `leftRear` or `rightRear`.
For example, `leftFrontPressure` is the front-left tire pressure.
Doors, windows, locks and tires reuse the vehicle telemetry response.
Linking the location channel enables GPS requests. Linking any smart charging channel enables one additional charging request per successful telemetry cycle.
Unavailable measurements are reported as `UNDEF`. Optional endpoint failures leave the primary telemetry available.

BYD can report `IDLE` with the cable connected or disconnected.
Missing measurements in a usable sample produce `UNDEF`.
When the vehicle is asleep or the service is unreachable, the Thing goes **OFFLINE** and keeps the last successful values.
Use `lastReport` and the Thing status when using readings in rules.

## Remote commands

Set the operation PIN in the BYD app, then enable **Enable Remote Commands** and enter the PIN in the Thing settings.
Link `remoteCommand` and `commandResult` to separate String Items.
Send one of these commands to the first Item and monitor the second.

| Command | Requested operation |
| --- | --- |
| `START_CLIMATE` | Precondition the cabin using the Thing target temperature and duration |
| `STOP_CLIMATE` | Stop cabin preconditioning |
| `LOCK`, `UNLOCK` | Lock or unlock the vehicle |
| `CLOSE_WINDOWS` | Close the windows |
| `FLASH_LIGHTS` | Flash the vehicle lights |

The binding verifies the PIN before the first command in a session. Only one command can be in progress.
The result changes from `PENDING` to `CONFIRMED` on a successful vehicle acknowledgement, `REJECTED` on an explicit negative acknowledgement or `UNCONFIRMED` on timeout or communication failure.
An unconfirmed command may already have executed. Check the vehicle or the BYD app before sending it again.
A disabled control reports `DISABLED`, an overlapping command or BYD code 6024 reports `BUSY`, and unknown commands report `INVALID: <value>`.
A cloud rejection before dispatch reports `REJECTED (code X)`. Only an explicit expired-session rejection permits one repeat of the trigger after login.
After receiving a serial, the binding retries only the result query. Door lock and other telemetry Items show measured state on the next poll.
Vehicle support varies by equipment, account permissions and BYD service availability.

## File-based example

```java
Thing bydvehicle:car:car "BYD Car" [ email="owner@example.invalid", password="YOUR_APP_PASSWORD", refreshInterval=15 ]
```

```java
Number:Dimensionless BydBattery "Battery [%.0f %unit%]" { channel="bydvehicle:car:car:battery", unit="%" }
Number:Length BydRange "Electric range [%.0f %unit%]" { channel="bydvehicle:car:car:range", unit="km" }
String BydCharging "Charging [%s]" { channel="bydvehicle:car:car:chargingStatus" }
String BydCommand { channel="bydvehicle:car:car:remoteCommand", autoupdate="false" }
String BydCommandResult { channel="bydvehicle:car:car:commandResult" }
```

## Polling and troubleshooting

The binding signs in, selects the vehicle and requests a telemetry sample.
If the cloud returns a request serial, it checks the result up to ten times at 1.5-second intervals.
Linked Item refreshes reuse the latest local sample. Polling can wake the T-Box and draw power from the 12 V battery. If a stored interval is below five minutes, the binding logs a warning and uses five minutes automatically.

- **Live data rejected (code 1001)** — login and the vehicle list can succeed even when live data is unavailable. For a shared car, check the guest permissions for the selected vehicle in the BYD app. The binding checks the alternative account role once after a role rejection. If the cloud rejects both roles as incorrect, the binding reports the first error and skips further role switches for that endpoint during the session. If the cloud accepts the alternative role but reports another API error, the binding remembers that role and reports the new error.
- **Login rejected** — verify the account credentials in the BYD app and check the clock on the openHAB host.
- **Check the vehicle VIN** — verify that the car appears in this account and enter its VIN if the account contains multiple vehicles.
- **No usable sample** — check when the app last received a vehicle report. Automatic polling resumes after the configured interval.
- **BYD code 1003** — check the system time on the openHAB host. The client uses the server date to compensate for clock differences over 30 seconds. A login rejected with code 1003 is retried once if that response changes the offset by more than 30 seconds. The new login uses the corrected request timestamp and the local system time for `serviceTime`. A clock error on a remote command trigger is returned immediately.
- **Session expired** — the binding logs in again and retries the rejected request once.

## Compatibility test on a vehicle

Repeat these checks with the same JAR on openHAB 5.2.x and 5.3.x.

1. In the Karaf console, use `bundle:list | grep -i byd` and confirm that the BYD bundle is Active.
2. Open the BYD Car Thing in Main UI and wait for it to become ONLINE.
3. Compare the battery percentage and last report time with the BYD app.
4. If remote control is already enabled and the parked vehicle is in view, send `FLASH_LIGHTS` once. Check the lights and the command result.

## Development

Use Java 21 and Maven. Start in a directory containing this binding checkout.

1. Clone the add-ons reactor and check out the 5.2.x branch.

   ```sh
   git clone --branch 5.2.x --single-branch https://github.com/openhab/openhab-addons.git
   cd openhab-addons
   ```

2. Copy the module into the reactor.

   ```sh
   module=bundles/org.openhab.binding.bydvehicle
   mkdir "$module"
   git -C ../openhab-binding-bydcar archive HEAD src pom.xml README.md NOTICE | tar -x -C "$module"
   ```

3. Add `<module>org.openhab.binding.bydvehicle</module>` under `<modules>` in `bundles/pom.xml`.
   The parent version in the binding POM must match the reactor version. This distribution uses `5.2.6-SNAPSHOT`.

4. Run the formatter, tests and verification from the reactor root.

   ```sh
   mvn -pl :org.openhab.binding.bydvehicle spotless:apply clean verify
   ```

5. Inspect the built bundle. The manifest must import Gson with a lower bound of 2.13 or earlier and require JavaSE 21.
   The bytecode must use the three-argument status method for offline errors. The final check fails if the 5.3-only overload appears.

   ```sh
   jar="$module/target/org.openhab.binding.bydvehicle-5.2.6-SNAPSHOT.jar"
   unzip -p "$jar" META-INF/MANIFEST.MF | perl -0777 -pe 's/\r?\n //g' | grep -E '^(Import-Package|Require-Capability):'
   javap -classpath "$jar" -c -p org.openhab.binding.bydvehicle.internal.VehicleHandler > "$module/target/VehicleHandler.bytecode"
   grep -F 'updateStatus:' "$module/target/VehicleHandler.bytecode"
   if grep -Fq 'updateStatus:(Lorg/openhab/core/thing/ThingStatusDetail;Ljava/lang/String;)V' "$module/target/VehicleHandler.bytecode"; then exit 1; fi
   ```

JUnit tests use synthetic vehicle responses and independent ciphertext fixtures produced with pyBYD 0.0.90.
The included lookup table comes from that release, which describes it as extracted from the mobile client.
Review the table's redistribution provenance with the openHAB maintainers before upstream submission.

[openHAB developer guide](https://www.openhab.org/docs/developer/) · [pyBYD protocol reference](https://github.com/jkaberg/pyBYD/tree/0.0.90) · [Third-party notice](NOTICE)
