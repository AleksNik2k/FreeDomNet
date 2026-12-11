# FreeDomNet

FreeDomNet is an Android MANET messenger with a WhatsApp-inspired interface. It combines Google's
Nearby Connections, an AODV route discovery implementation, end-to-end encrypted messages, and
encrypted local message history.

## Features

- Mobile ad hoc routing through Nearby Connections and AODV
- Direct peer chat and automatic route discovery
- Multihop delivery: intermediate nodes relay packets without accessing message plaintext
- Voice and video calls are intentionally not supported
- End-to-end encryption with ECDH and AES-GCM
- Delivery acknowledgements and automatic message retry
- Encrypted local SQLite message history
- WhatsApp-style chat list, search, bubbles, profile panel, and delivery states
- WhatsApp-style chat tabs, pinned/favorite/archive chats, reply/edit/delete actions
- Automatic 9-digit account UID assignment
- Password-protected profile export and import for account recovery
- Automatic MANET-address migration while preserving UID chat history
- Foreground MANET service keeps discovery and routing active while the app is closed
- Local Android notifications with in-notification quick replies
- 24-hour decentralized statuses distributed through the MANET
- Typing indicators, message reactions, text/media attachments
- Automatic local profile and chat-history backup

## Running

Run the app on physical Android devices. Wi-Fi/Bluetooth discovery and location-adjacent permissions
are not reliably available in an emulator. Grant Bluetooth, nearby devices, Wi-Fi, and location
permissions when requested.

Open the menu to set a nickname or enter another device's numeric MANET address. The app generates
a persistent address automatically on first launch.

## MANET Routing

The routing implementation follows the AODV concepts described in
[RFC 3561](https://tools.ietf.org/html/rfc3561): route requests, route replies, route expiry,
RERR packets, neighbor discovery, and queued payloads while a route is established.
