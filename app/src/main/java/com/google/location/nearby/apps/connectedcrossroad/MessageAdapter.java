package com.google.location.nearby.apps.connectedcrossroad;

import android.content.Context;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.card.MaterialCardView;

import java.text.DateFormat;
import java.util.List;
import java.util.Locale;

final class MessageAdapter extends ArrayAdapter<ChatMessage> {

    private String peerName = "Contact";

    MessageAdapter(Context context, List<ChatMessage> messages) {
        super(context, R.layout.item_message, messages);
    }

    void setPeerName(String peerName) {
        this.peerName = peerName;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View row = convertView == null
                ? LayoutInflater.from(getContext()).inflate(R.layout.item_message, parent, false)
                : convertView;
        ChatMessage message = getItem(position);
        if (message == null) {
            return row;
        }

        LinearLayout alignment = row.findViewById(R.id.messageAlignment);
        MaterialCardView bubble = row.findViewById(R.id.messageBubble);
        TextView header = row.findViewById(R.id.messageHeader);
        TextView body = row.findViewById(R.id.messageBody);
        TextView reaction = row.findViewById(R.id.messageReaction);

        alignment.setGravity(message.outgoing ? Gravity.END : Gravity.START);
        bubble.setCardBackgroundColor(getContext().getColor(message.outgoing
                ? R.color.outgoing_bubble : R.color.incoming_bubble));
        String time = DateFormat.getTimeInstance(DateFormat.SHORT)
                .format(message.timestamp);
        String status = message.outgoing
                ? (message.delivered ? getContext().getString(R.string.delivered_status)
                : getContext().getString(R.string.sent_status))
                : getContext().getString(R.string.received_status);
        header.setText(String.format(Locale.getDefault(), "%s  ·  %s",
                time, status));
        body.setText(message.deleted
                ? getContext().getString(R.string.deleted_message_text)
                : message.body + (message.edited
                        ? " " + getContext().getString(R.string.edited_message_label)
                        : ""));
        reaction.setText(message.reaction == null ? "" : message.reaction);
        reaction.setVisibility(message.reaction == null
                || message.reaction.isEmpty() ? View.GONE : View.VISIBLE);
        return row;
    }
}
