#!/usr/bin/env osascript -l JavaScript
// KeyWake macOS 原生 AppKit 无边框 Nothing 黑红插盘唤醒弹窗：
// - 右上角 ×（或 Esc）：退出码 1（无事发生）
// - 键盘 Enter（或点击主按钮）：退出码 0（直接进入 KeyWake 连接）

ObjC.import('Cocoa');
ObjC.import('stdlib');

function hexColor(r, g, b, a) {
  return $.NSColor.colorWithCalibratedRedGreenBlueAlpha(r / 255.0, g / 255.0, b / 255.0, a);
}

var app = $.NSApplication.sharedApplication;
app.setActivationPolicy($.NSApplicationActivationPolicyAccessory);

var exitCode = 1;

ObjC.registerSubclass({
  name: 'KeyWakePromptHandler',
  methods: {
    'onEnter:': {
      types: ['void', ['id']],
      implementation: function () {
        exitCode = 0;
        app.stop(null);
      }
    },
    'onClose:': {
      types: ['void', ['id']],
      implementation: function () {
        exitCode = 1;
        app.stop(null);
      }
    }
  }
});

// 允许无边框 NSWindow 接收键盘焦点（让用户直接盲敲 Enter / Esc）
ObjC.registerSubclass({
  name: 'KeyWakeKeyWindow',
  superclass: 'NSWindow',
  methods: {
    'canBecomeKeyWindow': {
      types: ['bool', []],
      implementation: function () { return true; }
    },
    'canBecomeMainWindow': {
      types: ['bool', []],
      implementation: function () { return true; }
    }
  }
});

var handler = $.KeyWakePromptHandler.alloc.init;

var W = 400, H = 216;
var screenFrame = $.NSScreen.mainScreen.frame;
var x = Math.round((screenFrame.size.width - W) / 2);
var y = Math.round((screenFrame.size.height - H) / 2 + 40);

var win = $.KeyWakeKeyWindow.alloc.initWithContentRectStyleMaskBackingDefer(
  $.NSMakeRect(x, y, W, H),
  $.NSWindowStyleMaskBorderless,
  $.NSBackingStoreBuffered,
  false
);
win.setOpaque(false);
win.setBackgroundColor($.NSColor.clearColor);
win.setLevel($.NSFloatingWindowLevel);
win.setHasShadow(true);

var root = $.NSView.alloc.initWithFrame($.NSMakeRect(0, 0, W, H));
root.setWantsLayer(true);
root.layer.setBackgroundColor(hexColor(18, 19, 24, 0.96).CGColor);
root.layer.setCornerRadius(22.0);
root.layer.setBorderWidth(1.2);
root.layer.setBorderColor(hexColor(242, 30, 24, 0.45).CGColor);
win.setContentView(root);

// 左上角 Nothing 正红呼吸点 + 品牌标
var dot = $.NSView.alloc.initWithFrame($.NSMakeRect(26, H - 39, 10, 10));
dot.setWantsLayer(true);
dot.layer.setBackgroundColor(hexColor(242, 30, 24, 1.0).CGColor);
dot.layer.setCornerRadius(5.0);
root.addSubview(dot);

var brand = $.NSTextField.labelWithString('KEYWAKE');
brand.setFrame($.NSMakeRect(43, H - 43, 120, 18));
brand.setTextColor(hexColor(160, 162, 174, 1.0));
brand.setFont($.NSFont.monospacedSystemFontOfSizeWeight(12, $.NSFontWeightBold));
root.addSubview(brand);

// 右上角 × 关闭按钮（同时绑定 Esc 键）
var closeBtn = $.NSButton.alloc.initWithFrame($.NSMakeRect(W - 44, H - 44, 28, 28));
closeBtn.setTitle('×');
closeBtn.setBordered(false);
closeBtn.setWantsLayer(true);
closeBtn.layer.setBackgroundColor(hexColor(40, 42, 52, 0.9).CGColor);
closeBtn.layer.setCornerRadius(14.0);
closeBtn.setFont($.NSFont.systemFontOfSizeWeight(17, $.NSFontWeightMedium));
closeBtn.setContentTintColor(hexColor(210, 212, 222, 1.0));
closeBtn.setKeyEquivalent('\x1b'); // Esc
closeBtn.setTarget(handler);
closeBtn.setAction('onClose:');
root.addSubview(closeBtn);

// 中间主标题：今天要演讲嘛！
var title = $.NSTextField.labelWithString('今天要演讲嘛！');
title.setFrame($.NSMakeRect(26, H - 102, W - 52, 36));
title.setTextColor(hexColor(244, 244, 248, 1.0));
title.setFont($.NSFont.systemFontOfSizeWeight(26, $.NSFontWeightBold));
root.addSubview(title);

var sub = $.NSTextField.labelWithString('已检测到你的专属 KeyWake 演讲 U 盘，按 Enter 立即进入连接');
sub.setFrame($.NSMakeRect(26, H - 128, W - 52, 20));
sub.setTextColor(hexColor(142, 144, 154, 1.0));
sub.setFont($.NSFont.systemFontOfSize(12.5));
root.addSubview(sub);

// 底部正红胶囊 Enter 主按钮（键盘直接敲 Enter 立即进入连接！）
var enterBtn = $.NSButton.alloc.initWithFrame($.NSMakeRect(26, 26, W - 52, 46));
var btnText = '●  开始连接   ↵ Enter';
enterBtn.setTitle(btnText);
enterBtn.setBordered(false);
enterBtn.setWantsLayer(true);
enterBtn.layer.setBackgroundColor(hexColor(242, 30, 24, 1.0).CGColor);
enterBtn.layer.setCornerRadius(23.0);
var attr = $.NSMutableAttributedString.alloc.initWithString(btnText);
var fullRange = $.NSMakeRange(0, btnText.length);
attr.addAttributeValueRange($.NSForegroundColorAttributeName, hexColor(255, 255, 255, 1.0), fullRange);
attr.addAttributeValueRange($.NSFontAttributeName, $.NSFont.systemFontOfSizeWeight(15, $.NSFontWeightBold), fullRange);
var para = $.NSMutableParagraphStyle.alloc.init;
para.setAlignment($.NSTextAlignmentCenter);
attr.addAttributeValueRange($.NSParagraphStyleAttributeName, para, fullRange);
enterBtn.setAttributedTitle(attr);
enterBtn.setKeyEquivalent('\r'); // 键盘直接按 Enter 键触发！
enterBtn.setTarget(handler);
enterBtn.setAction('onEnter:');
root.addSubview(enterBtn);

win.makeKeyAndOrderFront(null);
app.activateIgnoringOtherApps(true);
app.run;
win.orderOut(null);
$.exit(exitCode);
