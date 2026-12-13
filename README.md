# BYD Car Binding

This binding connects electric cars from BYD to openHAB through the European BYD cloud.
It reads battery level, range, odometer, doors, windows, locks, tire pressure, GPS position and charging information.
Optionally, it sends PIN-protected remote commands such as climate start or locking.

The binding uses the same cloud API as the BYD mobile app.
This API is not documented by BYD, and the binding is not affiliated with or endorsed by BYD.
BYD can change the API at any time, which can stop the binding until it is updated.

## Supported Things

| Thing Type | Thing Type UID   | Description                                   |
|------------|------------------|-----------------------------------------------|
| `car`      | `bydvehicle:car` | One car linked to a BYD app account in Europe |

Available measurements and commands depend on the model, its equipment and the account permissions.
The binding has been tested with these cars:

| Model            | Account                             | Tested                                                    |
|------------------|-------------------------------------|-----------------------------------------------------------|
| BYD ATTO 3 (EU)  | Owner account, Germany              | Telemetry and remote commands                             |
| BYD Dolphin (EU) | "Family and friends" guest, Austria | Battery level, odometer, last report; commands not tested |

Other BYD models using the same app are expected to work at least for battery level, range and odometer.
Channels without a measurement keep their last known state; a channel that the car never reports stays `NULL`.

Cars shared through **Family and friends** in the BYD app can be used with the guest account.
The owner controls the guest permissions in the BYD app.
Signing in with the binding can sign the same account out of the BYD app, so a separate guest account is a good choice.
Guest access does not guarantee live data or permission to use remote commands.

## Installation

This repository provides a community build of the binding until it is available in openHAB.

1. Download the binding JAR from the [latest release](https://github.com/SirDocBrown/openhab-binding-bydcar/releases/latest) and copy it to the openHAB `addons` folder.
   On a Docker or QNAP installation, use the host folder mounted at `/openhab/addons`.
1. Provide the protocol table, see [Protocol Table](#protocol-table).
1. Open **Settings → Things → + → BYD Car Binding → BYD Car**.
1. Enter the email address and password of your BYD app account.
   Leave `vin` empty if the account contains exactly one vehicle.
1. Wait for the Thing to become **ONLINE**, open its **Channels** tab and link Items.

### Protocol Table

The BYD cloud wraps all requests in an additional encryption layer, which the binding decodes with a lookup table.
This table is **not distributed** with the binding, because its redistribution rights are unclear.
It is part of [pyBYD](https://github.com/jkaberg/pyBYD) 0.0.90 as `src/pybyd/data/bangcle_tables.bin`.
Obtaining and using the file is your own decision and responsibility.

Place the file as `bangcle_tables.bin` in the folder `bydvehicle` inside the openHAB userdata folder:

| Installation                   | Path                                               |
|--------------------------------|----------------------------------------------------|
| openHABian, Debian/RPM package | `/var/lib/openhab/bydvehicle/bangcle_tables.bin`   |
| Docker                         | `/openhab/userdata/bydvehicle/bangcle_tables.bin`  |
| Manual installation            | `<openhab>/userdata/bydvehicle/bangcle_tables.bin` |

The openHAB user must be able to read the file.
Its SHA-256 checksum is `5d7577f6298441a393898a6283b043495f3918f80d86c41191d9cf48a1c99a1f`.
Without the file, the Thing goes OFFLINE with a message that names the expected path.
After placing the file, disable and enable the Thing.

### Compatibility

The binding requires Java 21.
The same JAR runs on openHAB 5.2.x and 5.3.x.

### Updating From an Earlier Version

Remove the previous BYD binding JAR from the `addons` folder before copying the new one.

Version 0.4.0 removes the old `bydvehicle:atto3` Thing type and changes the channel types of doors, windows, locks, tire pressures and the location.
The channel IDs are unchanged.
Delete the existing Thing and create a new `car` Thing, then link your Items to its channels again.
Do not run two Things with the same BYD account at the same time, because they sign each other out.

## Discovery

Discovery is not supported.
Add the `car` Thing manually.

## Thing Configuration

| Name                 | Type    | Description                                                              | Default | Required |
|----------------------|---------|--------------------------------------------------------------------------|---------|----------|
| `email`              | text    | Email address of the BYD app account                                     | N/A     | yes      |
| `password`           | text    | Password of the BYD app account                                          | N/A     | yes      |
| `vin`                | text    | Vehicle identification number, required if the account has several cars  | N/A     | no       |
| `refreshInterval`    | integer | Minutes between telemetry requests, minimum 5                            | 15      | no       |
| `enableControl`      | boolean | Allow remote commands                                                    | false   | no       |
| `controlPin`         | text    | Six-digit operation PIN set in the BYD app, required for remote commands | N/A     | no       |
| `climateTemperature` | integer | Target cabin temperature for `START_CLIMATE` in °C, 15 to 31             | 21      | no       |
| `climateDuration`    | integer | Run time of `START_CLIMATE` in minutes, 10 to 30 in steps of 5           | 15      | no       |

Each telemetry request wakes the telematics unit of the car, which draws power from the 12 V battery.
Keep the refresh interval as long as your use case allows.

## Channels

| Channel                                                                            | Type                 | Read/Write | Description                                                        |
|------------------------------------------------------------------------------------|----------------------|------------|--------------------------------------------------------------------|
| `battery`                                                                          | Number:Dimensionless | R          | State of charge of the traction battery                            |
| `range`                                                                            | Number:Length        | R          | Estimated electric range                                           |
| `odometer`                                                                         | Number:Length        | R          | Total distance driven                                              |
| `chargingStatus`                                                                   | String               | R          | `CHARGING`, `NOT_CHARGING`, `SCHEDULED` or `IDLE`                  |
| `lastReport`                                                                       | DateTime             | R          | Time of the sample reported by the car                             |
| `leftFrontDoor`, `rightFrontDoor`, `leftRearDoor`, `rightRearDoor`                 | Contact              | R          | Door open or closed                                                |
| `leftFrontWindow`, `rightFrontWindow`, `leftRearWindow`, `rightRearWindow`         | Contact              | R          | Window open or closed                                              |
| `leftFrontLock`, `rightFrontLock`, `leftRearLock`, `rightRearLock`                 | Switch               | R          | `ON` when the door is locked                                       |
| `leftFrontPressure`, `rightFrontPressure`, `leftRearPressure`, `rightRearPressure` | Number:Pressure      | R          | Tire pressure in the unit reported by the car                      |
| `trunk`                                                                            | Contact              | R          | Tailgate open or closed                                            |
| `location`                                                                         | Location             | R          | Last GPS position                                                  |
| `cableConnected`                                                                   | Switch               | R          | Charging cable connected                                           |
| `timeToFull`                                                                       | Number:Time          | R          | Remaining time until the battery is full                           |
| `scheduleEnabled`                                                                  | Switch               | R          | Charge schedule active                                             |
| `scheduleStart`, `scheduleEnd`                                                     | String               | R          | Start and end time of the charge schedule; the end can be `full`   |
| `scheduleRepeat`                                                                   | String               | R          | `s` for once, `e` for daily or a list of weekdays with Monday as 0 |
| `remoteCommand`                                                                    | String               | W          | Remote command, see [Remote Commands](#remote-commands)            |
| `commandResult`                                                                    | String               | R          | Outcome of the last remote command                                 |

`IDLE` can be reported with or without a connected cable.

The `location` channel and the charging channels (`cableConnected`, `timeToFull` and the `schedule` channels) cause one additional request each per refresh.
They are only requested while at least one of their channels is linked.

While the car sleeps, BYD reports some values, such as the door locks, as unavailable.
The binding then keeps the last known state of these channels, as it does for the location without a GPS fix.
When the car is asleep or the cloud cannot be reached, the Thing goes OFFLINE and the Items keep their last values.
Use `lastReport` to judge how current a value is.

## Remote Commands

To use remote commands, set an operation PIN in the BYD app.
Then enable `enableControl` and enter the PIN as `controlPin` in the Thing configuration.

| Command         | Effect                                                               |
|-----------------|----------------------------------------------------------------------|
| `START_CLIMATE` | Starts cabin climate with `climateTemperature` and `climateDuration` |
| `STOP_CLIMATE`  | Stops cabin climate                                                  |
| `LOCK`          | Locks the car                                                        |
| `UNLOCK`        | Unlocks the car                                                      |
| `CLOSE_WINDOWS` | Closes the windows                                                   |
| `FLASH_LIGHTS`  | Flashes the lights                                                   |

Remote commands act on the real car.
Enable them only on a trusted openHAB system, and review rules that send commands automatically.

The binding sends one command at a time and reports its progress in `commandResult`:

| Result              | Meaning                                                                    |
|---------------------|----------------------------------------------------------------------------|
| `PENDING`           | The command was accepted by the cloud and the binding waits for the result |
| `CONFIRMED`         | The car confirmed the command                                              |
| `REJECTED`          | The car or the cloud refused the command, or the PIN is wrong              |
| `REJECTED (code X)` | The cloud refused the command with error code X before it reached the car  |
| `BUSY`              | Another command is still running                                           |
| `UNCONFIRMED`       | No result was received; the command may have been executed                 |
| `DISABLED`          | Remote commands are not enabled                                            |
| `INVALID: <value>`  | The command is unknown                                                     |

An `UNCONFIRMED` command is never sent again automatically.
Check the car or the BYD app before repeating it.

After a `CONFIRMED` or `UNCONFIRMED` command, the binding refreshes the vehicle data 10 seconds later, so channels such as the door locks show the effect of the command.

## Full Example

### Thing Configuration

```java
Thing bydvehicle:car:mycar "BYD Car" [ email="me@example.com", password="secret", refreshInterval=15 ]
```

### Item Configuration

```java
Number:Dimensionless BydBattery       "Battery [%.0f %unit%]"       { channel="bydvehicle:car:mycar:battery" }
Number:Length        BydRange         "Range [%.0f %unit%]"         { channel="bydvehicle:car:mycar:range" }
String               BydCharging      "Charging [%s]"               { channel="bydvehicle:car:mycar:chargingStatus" }
DateTime             BydLastReport    "Last report [%1$tF %1$tR]"   { channel="bydvehicle:car:mycar:lastReport" }
Location             BydLocation      "Position"                    { channel="bydvehicle:car:mycar:location" }
String               BydCommand       "Command"                     { channel="bydvehicle:car:mycar:remoteCommand" }
String               BydCommandResult "Command result [%s]"         { channel="bydvehicle:car:mycar:commandResult" }
```

## Troubleshooting

| Thing status                                           | What to check                                                                                              |
|--------------------------------------------------------|------------------------------------------------------------------------------------------------------------|
| BYD rejected the request (code 1001)                   | Live data is not available for this account. For a shared car, check the guest permissions in the BYD app. |
| Login rejected or BYD rejected the request (code 1003) | Check the account credentials in the BYD app and the system time of the openHAB host.                      |
| Check the vehicle VIN                                  | The car is not in this account, or the account has several cars and `vin` is empty.                        |
| The vehicle has not supplied a usable sample           | The car is asleep. Polling continues with the next refresh.                                                |

Debug logging (`log:set DEBUG org.openhab.binding.bydvehicle` in the Karaf console) shows the requested endpoints, the BYD result codes and whether the account is used as owner or guest.
Passwords, the PIN and tokens are never logged.

## Development

Use Java 21 and Maven.
Build the binding inside the openHAB add-ons reactor on the 5.2.x branch, so that the JAR also runs on openHAB 5.2.

```sh
git clone --branch 5.2.x --single-branch https://github.com/openhab/openhab-addons.git
cd openhab-addons
module=bundles/org.openhab.binding.bydvehicle
mkdir "$module"
git -C ../openhab-binding-bydcar archive HEAD src pom.xml README.md NOTICE | tar -x -C "$module"
```

Add `<module>org.openhab.binding.bydvehicle</module>` under `<modules>` in `bundles/pom.xml`.
The parent version in `pom.xml` must match the reactor version (currently `5.2.6-SNAPSHOT`).
Then run the formatter, tests and verification from the reactor root:

```sh
mvn -pl :org.openhab.binding.bydvehicle spotless:apply clean verify
```

The handler uses the three-argument `updateStatus` method.
It is deprecated in openHAB 5.3 but still available in all 5.x releases, and it keeps the JAR compatible with openHAB 5.2.

The unit tests use synthetic cloud responses and ciphertext fixtures generated independently with pyBYD 0.0.90.
Tests that encode or decode need the protocol table: place `bangcle_tables.bin` in the project folder or pass its path with `-Dbydvehicle.tables=<path>`.
Without it, these tests are skipped.

## Acknowledgements

The protocol implementation is based on [pyBYD](https://github.com/jkaberg/pyBYD) 0.0.90 (MIT License).
The lookup table of the transport encryption is not part of this repository; see [Protocol Table](#protocol-table).

This binding was developed with the help of AI assistants (ChatGPT and Claude).
The author reviewed the changes and tested the binding together with community members on the cars listed above.
