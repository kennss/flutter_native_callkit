// swift-tools-version: 5.9

import PackageDescription

let package = Package(
    name: "flutter_native_callkit",
    platforms: [
        .iOS("15.0")
    ],
    products: [
        .library(name: "flutter-native-callkit", targets: ["flutter_native_callkit"])
    ],
    dependencies: [
        .package(name: "FlutterFramework", path: "../FlutterFramework")
    ],
    targets: [
        .target(
            name: "flutter_native_callkit",
            dependencies: [
                .product(name: "FlutterFramework", package: "FlutterFramework")
            ],
            resources: [
                .process("PrivacyInfo.xcprivacy")
            ]
        )
    ]
)
