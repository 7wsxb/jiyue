package com.jiyue.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;

/** Owns Android's media session and foreground notification for a single service. */
final class ReadAloudMedia {
    private static final int NOTIFICATION_ID = 2107;
    private static final String CHANNEL_ID = "read-aloud";
    private static final int REQUEST_CONTENT = 2100;
    private static final int REQUEST_PAUSE = 2101;
    private static final int REQUEST_STOP = 2102;
    private static final int REQUEST_NEXT = 2103;
    private static final int REQUEST_PREVIOUS = 2104;
    private static final int REQUEST_PLAY = 2105;
    private static final int PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT
            | PendingIntent.FLAG_IMMUTABLE;

    private final Service service;
    private final Handler main;
    private final MediaSession.Callback controls;
    private final NotificationManager notifications;
    private MediaSession mediaSession;
    private ReadAloudState published;
    private boolean foreground;

    ReadAloudMedia(Service service, Handler main, MediaSession.Callback controls) {
        this.service = service;
        this.main = main;
        this.controls = controls;
        notifications = (NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE);
        createChannel();
    }

    void update(ReadAloudState current, boolean resumeOnFocus) {
        if (current.isTerminal()) {
            if (mediaSession != null) updateMediaSession(current);
            close();
            return;
        }
        boolean needsForeground = current.isPlayingOrPreparing() || resumeOnFocus;
        // Sentence and highlight updates do not change the chapter-level system controls.
        if (foreground == needsForeground && sameControls(published, current)) return;
        ensureSession();
        updateMediaSession(current);
        published = current;
        if (notifications == null) return;
        Notification notification = buildNotification(current);
        if (needsForeground) {
            startForegroundSafely(notification);
        } else if (foreground) {
            service.stopForeground(Service.STOP_FOREGROUND_DETACH);
            foreground = false;
        }
        notifications.notify(NOTIFICATION_ID, notification);
    }

    private static boolean sameControls(ReadAloudState previous, ReadAloudState next) {
        return previous != null && previous.phase == next.phase && previous.speed == next.speed
                && previous.chapter == next.chapter && previous.chapterCount == next.chapterCount
                && previous.bookId.equals(next.bookId) && previous.bookTitle.equals(next.bookTitle)
                && previous.chapterTitle.equals(next.chapterTitle);
    }

    boolean ensureForegroundForResume(ReadAloudState state) {
        return foreground || (mediaSession != null && startForegroundSafely(buildNotification(state)));
    }

    void close() {
        published = null;
        if (foreground) {
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
        if (notifications != null) notifications.cancel(NOTIFICATION_ID);
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
    }

    private void ensureSession() {
        if (mediaSession != null) return;
        mediaSession = new MediaSession(service, "JiyueReadAloud");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(controls, main);
    }

    private boolean startForegroundSafely(Notification notification) {
        if (foreground) return true;
        try {
            service.startForeground(NOTIFICATION_ID, notification);
            foreground = true;
            return true;
        } catch (RuntimeException e) {
            foreground = false;
            return false;
        }
    }

    private void createChannel() {
        if (notifications == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "听书播放",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("离线听书的后台朗读与播放控制");
        channel.setSound(null, null);
        channel.enableVibration(false);
        notifications.createNotificationChannel(channel);
    }

    private Notification buildNotification(ReadAloudState current) {
        String title = current.bookTitle.isEmpty() ? "极阅听书" : current.bookTitle;
        String text;
        if (current.phase == ReadAloudState.Phase.PREPARING) text = "正在准备听书…";
        else if (current.phase == ReadAloudState.Phase.PAUSED) text = current.chapterTitle + " · 已暂停";
        else text = current.chapterTitle;
        Notification.Builder builder = new Notification.Builder(service, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_read_aloud_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPanelIntent(current.bookId))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(current.isPlayingOrPreparing());
        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken());
        int actions = 0;
        if (current.isPlayingOrPreparing()) {
            if (current.chapter > 0) {
                actions++;
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, "上一章",
                        serviceAction(ReadAloudService.ACTION_PREVIOUS, REQUEST_PREVIOUS)).build());
            }
            if (current.phase == ReadAloudState.Phase.PLAYING) {
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "暂停",
                        serviceAction(ReadAloudService.ACTION_PAUSE, REQUEST_PAUSE)).build());
            } else {
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "取消",
                        serviceAction(ReadAloudService.ACTION_STOP, REQUEST_STOP)).build());
            }
            actions++;
            if (current.chapterCount > 0 && current.chapter + 1 < current.chapterCount) {
                actions++;
                builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "下一章",
                        serviceAction(ReadAloudService.ACTION_NEXT, REQUEST_NEXT)).build());
            }
        } else if (current.phase == ReadAloudState.Phase.PAUSED) {
            builder.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_media_play, "继续",
                    openPanelIntent(current.bookId, REQUEST_PLAY)).build());
            actions++;
        }
        int[] indices = new int[actions];
        for (int i = 0; i < actions; i++) indices[i] = i;
        style.setShowActionsInCompactView(indices);
        builder.setStyle(style);
        return builder.build();
    }

    private PendingIntent serviceAction(String action, int requestCode) {
        Intent intent = new Intent(service, ReadAloudService.class).setAction(action);
        return PendingIntent.getService(service, requestCode, intent, PENDING_FLAGS);
    }

    private PendingIntent openPanelIntent(String bookId) {
        return openPanelIntent(bookId, REQUEST_CONTENT);
    }

    private PendingIntent openPanelIntent(String bookId, int requestCode) {
        Intent intent = new Intent(service, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(ReadAloudService.EXTRA_OPEN_LISTEN_BOOK, bookId);
        return PendingIntent.getActivity(service, requestCode, intent, PENDING_FLAGS);
    }

    private void updateMediaSession(ReadAloudState current) {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP;
        if (current.chapter > 0) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (current.chapterCount > 0 && current.chapter + 1 < current.chapterCount) {
            actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        }
        int playback;
        switch (current.phase) {
            case PREPARING: playback = PlaybackState.STATE_BUFFERING; break;
            case PLAYING: playback = PlaybackState.STATE_PLAYING; break;
            case PAUSED: playback = PlaybackState.STATE_PAUSED; break;
            case ERROR: playback = PlaybackState.STATE_ERROR; break;
            case FINISHED: playback = PlaybackState.STATE_STOPPED; break;
            default: playback = PlaybackState.STATE_NONE;
        }
        float rate = current.phase == ReadAloudState.Phase.PLAYING ? current.speed : 0f;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN, rate)
                .build());
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, current.bookTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, current.chapterTitle)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "极阅听书");
        mediaSession.setMetadata(metadata.build());
        mediaSession.setSessionActivity(openPanelIntent(current.bookId));
        mediaSession.setActive(!current.isTerminal());
    }
}
