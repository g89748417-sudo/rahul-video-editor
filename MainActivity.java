package com.rahul.videoeditor; // <-- अपना appId/package name

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(GallerySaverPlugin.class); // must be BEFORE super.onCreate
        registerPlugin(MediaAssetStorePlugin.class);
        registerPlugin(Media3ExportPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
