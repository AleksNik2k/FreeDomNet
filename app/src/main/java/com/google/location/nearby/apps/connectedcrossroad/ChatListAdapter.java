package com.google.location.nearby.apps.connectedcrossroad;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ChatListAdapter extends BaseAdapter {

    private final Context context;
    private final List<ChatStore.Contact> contacts = new ArrayList<>();

    ChatListAdapter(Context context) {
        this.context = context;
    }

    void setContacts(List<ChatStore.Contact> contacts) {
        this.contacts.clear();
        this.contacts.addAll(contacts);
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return contacts.size();
    }

    @Override
    public ChatStore.Contact getItem(int position) {
        return contacts.get(position);
    }

    @Override
    public long getItemId(int position) {
        return getItem(position).address;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View row = convertView == null
                ? LayoutInflater.from(context).inflate(R.layout.item_chat, parent, false)
                : convertView;
        ChatStore.Contact contact = getItem(position);
        TextView avatar = row.findViewById(R.id.chatAvatar);
        TextView name = row.findViewById(R.id.chatName);
        TextView preview = row.findViewById(R.id.chatPreview);
        TextView time = row.findViewById(R.id.chatTime);
        TextView unread = row.findViewById(R.id.chatUnread);

        String nickname = contact.nickname == null || contact.nickname.trim().isEmpty()
                ? context.getString(R.string.unknown_device) : contact.nickname;
        String first = nickname.trim().substring(0, 1).toUpperCase(Locale.getDefault());
        avatar.setText(first);
        name.setText(nickname);
        String uidPreview = contact.uid == null || contact.uid.isEmpty()
                ? String.format(Locale.getDefault(),
                        context.getString(R.string.chat_address_preview),
                        (int) contact.address)
                : context.getString(R.string.chat_uid_preview, contact.uid);
        preview.setText(contact.lastMessage == null ? uidPreview : contact.lastMessage);
        time.setText((contact.pinned ? "📌 " : "")
                + DateFormat.getTimeInstance(DateFormat.SHORT).format(contact.lastSeen));
        unread.setText(String.valueOf(contact.unreadCount));
        unread.setVisibility(contact.unreadCount > 0 ? View.VISIBLE : View.GONE);
        return row;
    }
}
