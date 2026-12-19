# Gloomhaven Secretariat Server (ghs-server)

[![Build and Deploy Release](https://github.com/Lurkars/ghs-server/actions/workflows/deploy.yml/badge.svg)](https://github.com/Lurkars/ghs-server/actions/workflows/deploy.yml) [![Build and Publish Release](https://github.com/Lurkars/ghs-server/actions/workflows/release.yml/badge.svg)](https://github.com/Lurkars/ghs-server/actions/workflows/release.yml) [![Publish Docker Image](https://github.com/Lurkars/ghs-server/actions/workflows/publish-docker-image.yml/badge.svg)](https://github.com/Lurkars/ghs-server/actions/workflows/publish-docker-image.yml)

This is a server component for the [Gloomhaven Secretariat](https://gloomhaven-secretariat.de) ([Source](https://github.com/Lurkars/gloomhavensecretariat)). It synchronises the game state between all clients via websockets. Access is controlled by specifying a **Game ID** in all messages.

It's a Java application that runs on most systems that run the old [Gloomhaven Helper](http://esotericsoftware.com/gloomhaven-helper) (by [Esoteric Software®](http://esotericsoftware.com)) desktop version. A headless mode is also integrated.

A public server is available at `gloomhaven-secretariat.de` port `8443` with `secure` option. I also maintain a public server list, so please contact me if you'd like to run a public instance yourself.

## Support

☕ [Buy me a coffee?](https://ko-fi.com/lurkars) (or [Donate directly via PayPal](https://paypal.me/Lurkars))

## How to run

This will run a basic server for a single game code (e.g. for a group, you can still use the multi-campaign feature).

### Quickstart

1. Install _Java 17_ (or higher) (**_Requirement changes with newer version!_**) _Runtime Environment_: [Installation Guide for different OS'](https://adoptium.net/en-GB/installation/)
2. Download the appropriate latest `jar` executable (without `-mariadb`- or `-postfix`-suffix) from the [latest release](https://github.com/Lurkars/ghs-server/releases/latest) assets.
3. Execute the `jar` file (should be working automatically with your Java Runtime Environment)
4. You should see a similar window:<br><img width="776" alt="image" src="./resources/Screenshot1.png">

   > ⚠️ **Important**: If you do not see any local IP address listed besides `localhost`, please check your Firewall settings! After allowing the application in your network and restarting the app, you should see your local IP starting with `192.[...]` in most cases!

5. Click the **Install latest client** button, afterwards window should look like this:<br><img width="776" alt="image" src="./resources/Screenshot2.png">
6. On any device in your local network, you should now be able to access the client with the listed address `http://192.[...]:8080/index.html` and connect to your server via `Host: 192.[...]`and `Port: 8080`.

   > ℹ️ **Notice**: Connecting from a different client running with HTTPS (like [gloomhaven-secretariat.de](https://gloomhaven-secretariat.de)) won't work! If you want the server to be accessbile from HTTPS, see [Enable SSL](#enable-ssl).

All data is stored in `<your-home-folder>/.ghs` ([List of home-folders for different OS'](https://en.wikipedia.org/wiki/Home_directory#Default_home_directory_per_operating_system)).
If you want to reset the server, stop it and delete the `ghs.sqlite*` database files in this directory.

## How to run (advanced)

If you want to configure your server in detail or create a public server, here are some advanced installation and configuration steps.

### Building and running with Docker

If you want to use Docker to run on port 8080, execute the following

```shell
docker pull gloomhavensecretariat/ghs-server
docker run --rm -p 8080:8080 --name ghs-server gloomhavensecretariat/ghs-server
```

If you want to configure the `application.properties` file, replace the `docker run` command with

```shell
docker run --rm -p 8080:8080 -v {local_path}:/root/.ghs --name ghs-server gloomhavensecretariat/ghs-server
```

The `.ghs` folder is now accessible from your `{local_path}`.

For use with docker compose, just run `docker compose up -d`.

### Serve the client

The Server is also able to serve the Client. Simply click on the "Install latest client" button in the GUI. Then you can open the client directly in your browser by clicking on the appropriate button.

If you are running headless, just download the zip file (NOT the source code!) of the [Gloomhaven Secretariat Release](https://github.com/Lurkars/gloomhavensecretariat/releases) and extract it to the folder `<your-home-folder>/.ghs/gloomhavensecretariat`. After that GHS is accessible at `http://{your-ip}:{server-port}` (`http://localhost:8080` with default values). To automatically install the latest client on startup, edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `ghs-server.lastestClientOnStartup=true`.

### External host

The server detects its address in the local network to show the client urls on startup and to prefill the default client settings. If the server is reachable under another address (e.g. a host name or behind a proxy), edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `ghs-server.externalHost=<host>`. This host is then preferred.

### Running headless

To run the server in headless mode, simply set the `-Djava.awt.headless=true` parameter for execution. For example `java -jar ghs-server-*.jar -Djava.awt.headless=true`.

### Change port

To run the server on a different port (default: 8080), edit the `application.properties` file in the GHS server config folder `<your-home-folder>/.ghs` and add the following line: `server.port=<NEW PORT>`.

Replace `<NEW PORT>` with the port of your choice.

### Running public

A public server will accept any **Game Code** and create a game for it. The **Game Code** is therefore more of an identifier for a single game than a password protection. To make a public server, edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `ghs-server.public=true`.

### Limit request size

By default, HTTP requests to the REST API are limited to `10MB`. To change the limit, edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `ghs-server.maxRequestSize=<size>` (e.g. `20MB`, `-1` disables the limit). Larger requests are rejected. Request bodies are only read after the **Game Code** is checked. Backups are not limited, they are written to disk directly after the authorization. Websocket messages are not affected by this setting.

Websocket messages and games are limited to `1MB`, change it with `ghs-server.maxMessageSize=<size>` (a buffer of this size is reserved for every connection). Each game can have up to `20` **Game Codes** (including permission codes), change it with `ghs-server.maxGameCodes=<count>`.

Each address can open up to `50` websocket connections (`ghs-server.maxConnections=<count>`, `0` disables the limit), local and loopback addresses (e.g. of a reverse proxy) are not limited. Connections which do not send a valid **Game Code** within `30` seconds are closed (`ghs-server.joinTimeout=<seconds>`).

### Limit invalid Game Codes

To protect **Game Codes** against guessing, each address can only use a limited number of unknown **Game Codes** (invalid codes and newly created games on a public server) within a time window, further attempts with a new **Game Code** are rejected until the window ends. Websocket connections already using a valid **Game Code** are not affected, all other requests of a blocked address are rejected, also with a valid **Game Code**. Invalid **Game Codes** on a websocket connection are answered with a delay and close the connection. Configure it in the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs`:

```
# attempts per address within the time window, 0 disables the limit
ghs-server.codeAttemptLimit=20
# time window in minutes
ghs-server.codeAttemptMinutes=10
# delay of the answer for an invalid Game Code in milliseconds
ghs-server.codeAttemptDelay=1000
```

IPv6 addresses of the same `/64` network count as one address.

If the server runs behind a reverse proxy, all requests share the address of the proxy. Add `server.forward-headers-strategy=native` to use the client address of the `X-Forwarded-For` header.

### Game cache

The most recently used games are kept in memory to not read them from the database for each message. To change the number of cached games (default `50`), add `ghs-server.gameCacheSize=<count>` to the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs`.

### Forced client ping

Edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `ghs-server.ping=<value in seconds>` to enable a forced ping on all clients to the server. This can keep the connection alive in some cases, where you experience regular disconnects.

### Enable SSL

If you want to connect to the server from a client using HTTPS (NOTE: this is not the case if you run your own client locally!), the websocket connection will be upgraded to wss by any modern browser. Therefore, connecting to a server on the local network is only possible if SSL is enabled. A self-signed certificate is already included (yes, including a hardcoded password visible to everyone). This is on purpose: it only exists to have an SSL option for a local setup out of the box. It does not protect anything, so for any setup reachable from outside your local network, use your own certificate (see below). So to easily enable SSL, just edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `server.ssl.enabled=true`. As a self-signed certificate is used, it is untrusted by all modern browsers. To connect, just type `https://{your-ip}:{server-port}` (`https://localhost:8080` with default values) and accept the security warnings. You should then be able to connect using SSL. (This must be done for each client).

To serve with your own certificate, overwrite the following properties in your `application.properties` file

```
server.ssl.key-store-type=
server.ssl.key-store=
server.ssl.key-store-password=
server.ssl.key-alias=
```

To generate a certificate file from your [Let's Encrypt](https://letsencrypt.org/) certificate, use

```
openssl pkcs12 -export -in fullchain.pem -inkey privkey.pem -CAfile chain.pem -caname root -name ghs-server -out ghs-server.p12
```

This will prompt for a password and then create a `ghs-server.p12` file which will be referenced as `server.ssl.key-store`.

#### Automatic HTTP

When running with SSL, a non-SSL server is automatically available on port `8081`. To change this port, edit the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs` and add the following line: `server.http.port=<HTTP PORT>`.

### Use PostgreSQL/MariaDB

It is possible to replace the sqlite database with a PostgreSQL or MariaDB database. Download the corresponding [artifact](https://github.com/Lurkars/ghs-server/releases/latest) or build your own package with profile `db-postgresql` or `db-mariadb`.

Afterwards, add the following lines to the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs`:

```
# keep those blank
spring.datasource.driverClassName=
spring.jpa.database-platform=

# postgresql: replace <database>, <username> and <password> to your needs, remove *mariadb* lines below
spring.liquibase.change-log=classpath:db/postgresql/main.xml
spring.datasource.url=jdbc:postgresql://localhost/<database>
spring.datasource.username=<username>
spring.datasource.password=<password>

# mariadb: replace <database>, <username> and <password> to your needs, remove *postgresql* lines above
spring.liquibase.change-log=classpath:db/mariadb/main.xml
spring.datasource.url=jdbc:mariadb://localhost:3306/<database>
spring.datasource.username=<username>
spring.datasource.password=<password>
```

### Use as GHS Backup Server

You can also use the server component to be used as GHS Backup Server to accept game payloads and store to file system. The upload url is `http://{your-ip}:{server-port}/backup/{FILENAME}` with `POST` and requires a Token in `Authorization Header` for authorization. Without a configured token, all backups are rejected. To enable, add the following lines to the `application.properties` file in the GHS server configuration folder `<your-home-folder>/.ghs`:

```
# replace <path-to-backup> with an accessible path to store the backup files and <token> as authorization header for authentication.
ghs-server.backup.path=<path-to-backup>
ghs-server.backup.authorization=<token>
```

> ⚠️ **Note**: If you are running ghs-server behind a **nginx reverse proxy**, nginx's default `client_max_body_size` is **1 MB**, which can cause `413 Request Entity Too Large` errors for larger game states. Add `client_max_body_size 10m;` (or a higher value) to your nginx `location` or `server` block to fix this.

On client side, enable _Automatic Backups_ under _Data Management_ and configure with the following

| Parameter            | Value                                              | Description                                                                                                                                                                                                                                                   |
| -------------------- | -------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Upload url           | `http://{your-ip}:{server-port}/backup/{FILENAME}` | `{FILENAME}` and `{WINDOWS_FILENAME}` (to exclude special characters) are placeholders and get automatically replaced with `ghs-autobackup-<timestamp>.json`. If you choose not to use `{FILENAME}` you must have some filename after the `/backup/` endpoint |
| Method               | POST                                               |                                                                                                                                                                                                                                                               |
| Authorization Header | \<token\>                                          | The token you used in the server's `application.properties` file                                                                                                                                                                                              |

## How to use with GHS

Go to the main menu in Gloomhaven Secretariat (GHS) and click on **Connect to Server**. Enter the IP/Hostname of the server in **Host** (on the same machine just use `localhost`), set **Port** to `8080` (if not changed default port).

When you run the game for the first time, simply select a **Game Code** of your choice. This will create a new game with that **Game Code**. After that, each time you connect to the server, you will need to set the same **Game Code** (it is now unchangeable!). Alternatively, you can make the instance [public](#running-public) to allow multiple games/Game Codes.

## Missing / Coming

- updated GUI (it's more of a placeholder now)
  - add/change/update Game Codes/permissions
- optional: track undo/redo on server too

## Workarounds

- The database is a simple `ghs.sqlite` file (with the write-ahead log files `ghs.sqlite-wal` and `ghs.sqlite-shm`) in the GHS server config folder `<your-home-folder>/.ghs`. You can manipulate the file directly with `Sqlite`. To reset the database, stop the server and delete the `sqlite` files.
- To write all **Game Codes** to syslog in clear text on startup, enable `ghs-server.gameCodesDump=true` in the `application.properties`.

## Privacy

This application does NOT collect any personal data other than GHS game state, authentication and permission data. Please note that this data is NOT ENCRYPTED. Be aware that you must trust any third party provider of a server component not to collect any other data such as IP addresses.

## Copyright / License

Gloomhaven and all related properties, images and text are owned by [Cephalofair Games](https://cephalofair.com).

The source code is licensed under [AGPL](/LICENSE)

## Personal disclaimer

This is a hobby project I do in my spare time. The software fills a practical need due to the demise of the original Helper application, so I am following the **Quick'n'Dirty** approach to get things done quickly. This of course leads to a lack of quality and testing and the code base is definitely not in line with my profession.
