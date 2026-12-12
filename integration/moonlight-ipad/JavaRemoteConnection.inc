// Moonlight common has one process-wide decoder, listener and control stream.
// initLock serializes start and drain on background queues. The short owner
// lock is separate so the UI can interrupt a blocking handshake immediately.
static Connection *jrActiveConnection;

static void JRDrainLocked(Connection *owner, BOOL started) {
    @synchronized(Connection.class) {
        if (!owner || jrActiveConnection != owner) return;
        jrActiveConnection = nil;
    }
    // A failed LiStartConnection has already drained common.
    if (started) LiStopConnection();
    _callbacks = nil;
    renderer = nil;
}

- (void)jrcApplyWidth:(int)width height:(int)height fps:(int)fps {
    @synchronized(Connection.class) {
        if (self.cancelled || jrActiveConnection != self) return;
    }
    [_jrRenderer jrcApplyWidth:width height:height fps:fps];
}

- (void)terminate {
    [self cancel];
    @synchronized(Connection.class) {
        if (jrActiveConnection != self) return;
        LiInterruptConnection();
    }
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        [initLock lock];
        JRDrainLocked(self, YES);
        [initLock unlock];
    });
}

- (void)main {
    [initLock lock];
    @try {
        if (self.cancelled || !_jrListener) return;
        // Reconnect can win the queue race with the preceding async stop.
        if (jrActiveConnection) {
            if (!jrActiveConnection.cancelled) {
                [_jrListener launchFailed:@"上一条连接尚未结束，请稍后重试。"];
                return;
            }
            JRDrainLocked(jrActiveConnection, YES);
        }
        @synchronized(Connection.class) {
            if (self.cancelled || !_jrListener) return;
            renderer = _jrRenderer;
            _callbacks = _jrListener;
            jrActiveConnection = self;
        }
        int result = LiStartConnection(&_serverInfo, &_streamConfig, &_clCallbacks,
                                       &_drCallbacks, &_arCallbacks, NULL, 0, NULL, 0);
        if (result != 0 || self.cancelled) JRDrainLocked(self, result == 0);
    } @finally {
        [initLock unlock];
    }
}
