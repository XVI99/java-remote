- (void)discoverHost:(NSString *)hostAddress withCallback:(void (^)(TemporaryHost *, NSString *))callback {
    NSArray<NSString *> *parts = [hostAddress componentsSeparatedByString:@":"];
    struct in_addr address;
    NSInteger port = 47989;
    BOOL valid = parts.count == 1 || parts.count == 2;
    if (parts.count == 2) {
        NSString *number = parts.lastObject;
        NSCharacterSet *nonDigits = [[NSCharacterSet characterSetWithCharactersInString:@"0123456789"] invertedSet];
        valid = number.length > 0 && number.length <= 5 &&
                [number rangeOfCharacterFromSet:nonDigits].location == NSNotFound;
        if (valid) port = number.integerValue;
    }
    if (!valid || inet_pton(AF_INET, parts.firstObject.UTF8String, &address) != 1 ||
        (ntohl(address.s_addr) & 0xffc00000U) != 0x64400000U || port < 1029 || port > 65514) {
        callback(nil, @"请输入 Windows 主机的 Tailscale IPv4。使用自定义端口时，请填写 IP:端口。");
        return;
    }

    NSString *endpoint = [NSString stringWithFormat:@"%@:%ld", parts.firstObject, (long)port];
    ServerInfoResponse *response = [self getServerInfoResponseForAddress:endpoint];
    if (![response isStatusOk]) {
        callback(nil, @"无法连接主机。请确认两端已连接 Tailscale，且 Windows 主机正在运行受控 Sunshine。");
        return;
    }

    TemporaryHost *host = [TemporaryHost new];
    host.activeAddress = host.address = endpoint;
    host.state = StateOnline;
    [response populateHost:host];
    if (!host.uuid.length || !host.name.length) {
        callback(nil, @"主机未返回完整的设备信息。");
        return;
    }
    if (![self addHostToDiscovery:host]) {
        callback(nil, @"设备已在列表中，地址已更新。");
        return;
    }
    callback(host, nil);
}
