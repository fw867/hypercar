package com.autonavi.amapauto.adapter;

import com.autonavi.amapauto.adapter.ISetter;

interface IAmapAutoService {
    // AMap Auto 9.5 transaction 3. AIDL method IDs start at zero.
    ISetter getSetter() = 2;
}
