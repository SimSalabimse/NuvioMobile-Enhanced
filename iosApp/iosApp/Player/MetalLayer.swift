import Foundation
import UIKit
import QuartzCore
import CoreVideo
import Metal
import ObjectiveC

/// Player view and layer changes belong on the main thread. mpv's `vo` thread
/// must not lay out a UIView; Auto Layout asserts and the process dies.
enum PlayerSurfaceThreading {
    static var isMainThread: Bool { Thread.isMainThread }

    static func assertMainThread(_ what: StaticString = #function) {
        #if DEBUG
        precondition(Thread.isMainThread, "\(what) changes the player view off the main thread")
        #endif
    }
}

/// Core Animation work mpv does on its `vo` thread.
///
/// `commit` and `flush` on a thread that is not main lay out every UIView
/// still attached above the layer. `ComposeContainerView.layoutSubviews`
/// then runs off the main thread and Auto Layout aborts. Callers flush only
/// after the layer has left the view. A nested call only commits, so a flush
/// cannot close the transaction that is still open around it.
enum VoThreadTransactions {
    private static let depthKey = "nuvio.voTransactionDepth"

    static func perform(_ body: () -> Void) {
        _ = performValue(body)
    }

    static func performValue<T>(_ body: () -> T) -> T {
        guard !Thread.isMainThread else { return body() }
        let depth = currentDepth()
        Thread.current.threadDictionary[depthKey] = NSNumber(value: depth + 1)
        defer {
            Thread.current.threadDictionary[depthKey] = NSNumber(value: depth)
            if depth == 0 {
                CATransaction.flush()
            }
        }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let value = body()
        CATransaction.commit()
        return value
    }

    /// Clears a transaction left by something that did not go through `perform`.
    /// Does nothing while a `perform` call is still open.
    static func flushIfIdle() {
        guard !Thread.isMainThread else { return }
        if currentDepth() == 0 {
            CATransaction.flush()
        }
    }

    private static func currentDepth() -> Int {
        (Thread.current.threadDictionary[depthKey] as? NSNumber)?.intValue ?? 0
    }
}

class MetalLayer: CAMetalLayer {
    weak var pictureInPictureSink: PlayerPictureInPictureController?
    private let pictureInPictureLock = NSLock()
    private var consumesVideo = false
    private var presentationGeneration: UInt = 0
    private var presentationObserver: (generation: UInt, callback: (TimeInterval) -> Void)?

    func observeNextPresentedDrawable(_ callback: @escaping (TimeInterval) -> Void) {
        pictureInPictureLock.lock()
        presentationGeneration &+= 1
        presentationObserver = (presentationGeneration, callback)
        pictureInPictureLock.unlock()
    }

    func cancelPresentationObserver() {
        pictureInPictureLock.lock()
        presentationGeneration &+= 1
        presentationObserver = nil
        pictureInPictureLock.unlock()
    }

    private func attachPresentationObserver(to drawable: CAMetalDrawable, generation: UInt?) {
        guard let generation else { return }
        pictureInPictureLock.lock()
        let observer = presentationObserver?.generation == generation ? presentationObserver : nil
        if observer != nil { presentationObserver = nil }
        pictureInPictureLock.unlock()
        if let observer {
            let notify: (TimeInterval) -> Void = { [weak self] time in
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.pictureInPictureLock.lock()
                    let current = self.presentationGeneration == generation
                    self.pictureInPictureLock.unlock()
                    if current { observer.callback(time) }
                }
            }
#if targetEnvironment(simulator)
            notify(CACurrentMediaTime())
#else
            drawable.addPresentedHandler { notify($0.presentedTime) }
#endif
        }
    }

    @objc var nuvioPiPConsumesVideo: Bool {
        get {
            pictureInPictureLock.lock()
            defer { pictureInPictureLock.unlock() }
            return consumesVideo
        }
        set {
            pictureInPictureLock.lock()
            consumesVideo = newValue
            pictureInPictureLock.unlock()
        }
    }

    @objc func nuvioEnqueuePiPFrame(_ pixelBuffer: CVPixelBuffer, presentationTime: Double, isPictureInPictureFrame: Bool) {
        pictureInPictureSink?.submit(pixelBuffer, pts: presentationTime, isPictureInPictureFrame: isPictureInPictureFrame, doviMetadata: nil)
    }

    @objc func nuvioEnqueuePiPFrame(_ pixelBuffer: CVPixelBuffer, presentationTime: Double, isPictureInPictureFrame: Bool, doviMetadata: Data?) {
        pictureInPictureSink?.submit(pixelBuffer, pts: presentationTime, isPictureInPictureFrame: isPictureInPictureFrame, doviMetadata: doviMetadata)
    }

    var onDrawablePresented: ((CAMetalDrawable) -> Void)?

    var onRenderingSuspensionChanged: ((Bool, String) -> Void)?

    var isDrawableCaptureArmed: Bool {
        get {
            captureLock.lock()
            defer { captureLock.unlock() }
            return storedIsDrawableCaptureArmed
        }
        set {
            captureLock.lock()
            storedIsDrawableCaptureArmed = newValue
            captureLock.unlock()
        }
    }

    var capturesWithoutPresentation: Bool {
        get {
            captureLock.lock()
            defer { captureLock.unlock() }
            return storedCapturesWithoutPresentation
        }
        set {
            captureLock.lock()
            storedCapturesWithoutPresentation = newValue
            captureLock.unlock()
        }
    }

    private(set) var capturedDrawableCount: UInt64 = 0

    private(set) var nextDrawableCallCount: UInt64 = 0

    private var storedIsDrawableCaptureArmed = false
    private var storedCapturesWithoutPresentation = false
    private var pendingDrawable: CAMetalDrawable?
    private let captureLock = NSLock()

    private static let failureThresholdBeforeSuspension = 2
    private static let suspendedRetryInterval: CFTimeInterval = 1.0
    private static let suspendedIdleSleep: TimeInterval = 0.03

    private var isRenderingSuspended = false
    private var isSuspensionLatched = false
    private var consecutiveAcquisitionFailures = 0
    private var lastSuspendedProbeTime: CFTimeInterval = 0

    var isSuspended: Bool {
        captureLock.lock()
        defer { captureLock.unlock() }
        return isRenderingSuspended
    }

    var preferredDrawableSize: CGSize?

    var onPreferredDrawableSizeRestored: ((CGSize, CGSize) -> Void)?

    private let teardownLock = NSLock()
    private var sealedForVoThreadExit = false
    private var detachedFromView = false

    /// Main thread, before the layer leaves the view and before `vo` is joined.
    func sealForVoThreadExit() {
        teardownLock.lock()
        sealedForVoThreadExit = true
        teardownLock.unlock()
    }

    /// Main thread, after `removeFromSuperlayer`. A sealed layer that is
    /// still in the view must not allocate a drawable: that flush can lay
    /// the hosting UIView out on `vo`. Once it is detached, a real drawable
    /// lets MoltenVK return to mpv so `stop` can end the render loop.
    func markDetachedFromView() {
        teardownLock.lock()
        detachedFromView = true
        teardownLock.unlock()
    }

    /// The same layer is put back after a GPU-loss rebuild. Teardown joins
    /// `vo` before this runs, so the new `vo` thread is the next writer.
    func resumeVoThreadLayerWork() {
        teardownLock.lock()
        sealedForVoThreadExit = false
        detachedFromView = false
        teardownLock.unlock()
    }

    var refusesVoThreadLayerWork: Bool {
        teardownLock.lock()
        defer { teardownLock.unlock() }
        return sealedForVoThreadExit
    }

    private var allowsDetachedDrawable: Bool {
        teardownLock.lock()
        defer { teardownLock.unlock() }
        return sealedForVoThreadExit && detachedFromView
    }

    private let geometryLock = NSLock()
    private var publishedDrawableSize: CGSize?
    private var publishedDrawableTicket: UInt = 0
    private var publishedBounds: CGRect?
    private var publishedBoundsTicket: UInt = 0
    private var publishedPosition: CGPoint?
    private var publishedPositionTicket: UInt = 0
    private var publishedContentsScale: CGFloat?
    private var publishedContentsScaleTicket: UInt = 0

    /// True only once this layer has left every UIView. A commit before that
    /// runs `layoutSubviews` on `vo`.
    func voMayCommitTransaction() -> Bool {
        guard !Thread.isMainThread else { return false }
        teardownLock.lock()
        let detached = detachedFromView
        teardownLock.unlock()
        guard detached else { return false }
        return !isInUIViewLayerTree()
    }

    private func isInUIViewLayerTree() -> Bool {
        var current: CALayer? = self
        while let layer = current {
            if layer.delegate is UIView { return true }
            current = layer.superlayer
        }
        return false
    }

    override var drawableSize: CGSize {
        get {
            if !Thread.isMainThread {
                geometryLock.lock()
                let cached = publishedDrawableSize
                geometryLock.unlock()
                if let cached { return cached }
            }
            return super.drawableSize
        }
        set { publishDrawableSize(newValue) }
    }

    override var bounds: CGRect {
        get {
            if !Thread.isMainThread {
                geometryLock.lock()
                let cached = publishedBounds
                geometryLock.unlock()
                if let cached { return cached }
            }
            return super.bounds
        }
        set { publishBounds(newValue) }
    }

    override var position: CGPoint {
        get {
            if !Thread.isMainThread {
                geometryLock.lock()
                let cached = publishedPosition
                geometryLock.unlock()
                if let cached { return cached }
            }
            return super.position
        }
        set { publishPosition(newValue) }
    }

    override var contentsScale: CGFloat {
        get {
            if !Thread.isMainThread {
                geometryLock.lock()
                let cached = publishedContentsScale
                geometryLock.unlock()
                if let cached { return cached }
            }
            return super.contentsScale
        }
        set { publishContentsScale(newValue) }
    }

    override var contents: Any? {
        get { return super.contents }
        set { publishContents(newValue) }
    }

    /// MoltenVK writes `drawableSize` from `vo` inside `vkCreateSwapchainKHR`.
    /// The write is remembered for that thread and applied on main. Doing it
    /// here, inside a flushed transaction, lays the hosting view out on `vo`.
    private func publishDrawableSize(_ requested: CGSize) {
        guard Int(requested.width) > 1 && Int(requested.height) > 1 else { return }
        let applied: CGSize
        let restore: (CGSize, CGSize)?
        if let preferred = preferredDrawableSize,
           requested.width < preferred.width || requested.height < preferred.height {
            applied = preferred
            restore = (requested, preferred)
        } else {
            applied = requested
            restore = nil
        }
        let fromVo = !Thread.isMainThread
        guard !fromVo || !refusesVoThreadLayerWork else { return }
        geometryLock.lock()
        publishedDrawableSize = applied
        publishedDrawableTicket &+= 1
        let ticket = publishedDrawableTicket
        geometryLock.unlock()
        let apply = {
            guard self.drawableTicketStill(ticket) else { return }
            // A write queued by `vo` is dropped once teardown has sealed the
            // layer. A main-thread write still applies.
            guard !fromVo || !self.refusesVoThreadLayerWork else { return }
            self.applyDrawableSizeOnMain(applied)
            if let restore {
                self.onPreferredDrawableSizeRestored?(restore.0, restore.1)
            }
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async { [weak self] in
                guard self != nil else { return }
                apply()
            }
        }
    }

    private func drawableTicketStill(_ ticket: UInt) -> Bool {
        geometryLock.lock()
        let current = publishedDrawableTicket == ticket
        geometryLock.unlock()
        return current
    }

    private func applyDrawableSizeOnMain(_ size: CGSize) {
        super.drawableSize = size
    }

    private func publishBounds(_ requested: CGRect) {
        publishGeometry(
            remember: {
                self.publishedBounds = requested
                self.publishedBoundsTicket &+= 1
                return self.publishedBoundsTicket
            },
            current: { self.publishedBoundsTicket == $0 },
            apply: { self.applyBoundsOnMain(requested) }
        )
    }

    private func applyBoundsOnMain(_ rect: CGRect) {
        super.bounds = rect
    }

    private func publishPosition(_ requested: CGPoint) {
        publishGeometry(
            remember: {
                self.publishedPosition = requested
                self.publishedPositionTicket &+= 1
                return self.publishedPositionTicket
            },
            current: { self.publishedPositionTicket == $0 },
            apply: { self.applyPositionOnMain(requested) }
        )
    }

    private func applyPositionOnMain(_ point: CGPoint) {
        super.position = point
    }

    private func publishContentsScale(_ requested: CGFloat) {
        publishGeometry(
            remember: {
                self.publishedContentsScale = requested
                self.publishedContentsScaleTicket &+= 1
                return self.publishedContentsScaleTicket
            },
            current: { self.publishedContentsScaleTicket == $0 },
            apply: { self.applyContentsScaleOnMain(requested) }
        )
    }

    private func applyContentsScaleOnMain(_ scale: CGFloat) {
        super.contentsScale = scale
    }

    private func publishContents(_ requested: Any?) {
        guard Thread.isMainThread || !refusesVoThreadLayerWork else { return }
        if Thread.isMainThread {
            applyContentsOnMain(requested)
            return
        }
        DispatchQueue.main.async { [weak self] in
            guard let self, !self.refusesVoThreadLayerWork else { return }
            self.applyContentsOnMain(requested)
        }
    }

    private func applyContentsOnMain(_ value: Any?) {
        super.contents = value
    }

    /// `remember` and `current` run under `geometryLock` only for the ticket
    /// update. `apply` runs on the main thread and must not take that lock
    /// around `super`, so the getter can still read the cache.
    private func publishGeometry(
        remember: () -> UInt,
        current: @escaping (UInt) -> Bool,
        apply: @escaping () -> Void
    ) {
        let fromVo = !Thread.isMainThread
        guard !fromVo || !refusesVoThreadLayerWork else { return }
        geometryLock.lock()
        let ticket = remember()
        geometryLock.unlock()
        let run = {
            self.geometryLock.lock()
            let still = current(ticket)
            self.geometryLock.unlock()
            guard still, !fromVo || !self.refusesVoThreadLayerWork else { return }
            apply()
        }
        if Thread.isMainThread {
            run()
        } else {
            DispatchQueue.main.async { [weak self] in
                guard self != nil else { return }
                run()
            }
        }
    }

    override var wantsExtendedDynamicRangeContent: Bool {
        get { return super.wantsExtendedDynamicRangeContent }
        set {
            if Thread.isMainThread {
                super.wantsExtendedDynamicRangeContent = newValue
            } else {
                DispatchQueue.main.async {
                    super.wantsExtendedDynamicRangeContent = newValue
                }
            }
        }
    }

    func setRenderingSuspended(_ suspended: Bool, reason: String) {
        captureLock.lock()
        let changed = isRenderingSuspended != suspended
        isRenderingSuspended = suspended
        isSuspensionLatched = suspended
        consecutiveAcquisitionFailures = 0
        lastSuspendedProbeTime = suspended ? CACurrentMediaTime() : 0
        let stale = pendingDrawable
        pendingDrawable = nil
        captureLock.unlock()

        withExtendedLifetime(stale) {}

        if changed { notifyRenderingSuspension(suspended, reason: reason) }
    }

    func releasePendingDrawable() {
        captureLock.lock()
        let stale = pendingDrawable
        pendingDrawable = nil
        captureLock.unlock()
        withExtendedLifetime(stale) {}
    }

    override func nextDrawable() -> CAMetalDrawable? {
        if refusesVoThreadLayerWork {
            if voMayCommitTransaction() {
                // The layer is off the view, so this flush cannot lay one out.
                VoThreadTransactions.flushIfIdle()
            }
            if !Thread.isMainThread {
                // MoltenVK retries a nil drawable without returning to mpv.
                // Sleep so that retry is not a hot loop. A permanent nil
                // still never gets back to mpv, and `mpv_terminate_destroy`
                // does not finish.
                Thread.sleep(forTimeInterval: Self.suspendedIdleSleep)
            }
            releasePendingDrawable()
            // The layer is off the window once it is detached. super.nextDrawable
            // waits there for a drawable that does not arrive, and that wait
            // sits on the vo thread that `mpv_terminate_destroy` joins.
            // `stop` has already run, while this call still returned a drawable.
            guard allowsDetachedDrawable, !Thread.isMainThread else { return nil }
            return nil
        }
        captureLock.lock()
        nextDrawableCallCount &+= 1
        if isRenderingSuspended {
            let now = CACurrentMediaTime()
            let shouldProbe = now - lastSuspendedProbeTime >= Self.suspendedRetryInterval
            if shouldProbe {
                lastSuspendedProbeTime = now
            }
            let stale = pendingDrawable
            pendingDrawable = nil
            captureLock.unlock()
            withExtendedLifetime(stale) {}

            guard shouldProbe else {
                Thread.sleep(forTimeInterval: Self.suspendedIdleSleep)
                return nil
            }
        } else {
            captureLock.unlock()
        }

        pictureInPictureLock.lock()
        let observerGeneration = presentationObserver?.generation
        pictureInPictureLock.unlock()
        // While this layer is in a UIView, do not commit or flush here.
        // MoltenVK's swapchain resize used to flush `drawableSize` on `vo`,
        // and that flush laid `ComposeContainerView` out off the main thread.
        // Geometry writes are applied on main. A detached layer may still
        // commit: nothing above it is a UIView.
        let drawable = voMayCommitTransaction()
            ? VoThreadTransactions.performValue { super.nextDrawable() }
            : super.nextDrawable()
        if let drawable {
            VoThreadPresent.install(on: drawable)
            attachPresentationObserver(to: drawable, generation: observerGeneration)
        }
        let acquisitionFailed = drawable == nil

        captureLock.lock()
        var didSuspend = false
        var didResume = false
        if acquisitionFailed {
            consecutiveAcquisitionFailures += 1
            if !isRenderingSuspended &&
                consecutiveAcquisitionFailures >= Self.failureThresholdBeforeSuspension {
                isRenderingSuspended = true
                lastSuspendedProbeTime = CACurrentMediaTime()
                didSuspend = true
            }
        } else {
            consecutiveAcquisitionFailures = 0
            if isRenderingSuspended && !isSuspensionLatched {
                isRenderingSuspended = false
                lastSuspendedProbeTime = 0
                didResume = true
            }
        }

        let suspendedNow = isRenderingSuspended
        let armed = storedIsDrawableCaptureArmed
        let handler = onDrawablePresented
        let deferred = storedCapturesWithoutPresentation && !suspendedNow
        let previous = pendingDrawable
        #if targetEnvironment(simulator)
        // iPhoneSimulator 27.0's CAMetalDrawable has no addPresentedHandler.
        // Hold this drawable and deliver it on the next frame, after the
        // renderer has submitted it. Device builds use the presented callback.
        let holdForLaterCapture = !deferred && !suspendedNow && armed && handler != nil && drawable != nil
        pendingDrawable = (deferred || holdForLaterCapture) ? drawable : nil
        #else
        pendingDrawable = deferred ? drawable : nil
        #endif
        captureLock.unlock()

        if didSuspend { notifyRenderingSuspension(true, reason: "drawable-acquisition-stalled") }
        if didResume { notifyRenderingSuspension(false, reason: "drawable-acquired") }

        guard !suspendedNow else { return drawable }

        guard armed, let drawable, let handler else { return drawable }

        if deferred {
            if let previous {
                captureLock.lock()
                capturedDrawableCount &+= 1
                captureLock.unlock()
                deliverPresented(previous, handler: handler)
            }
            return drawable
        }

        #if targetEnvironment(simulator)
        if let previous {
            captureLock.lock()
            capturedDrawableCount &+= 1
            captureLock.unlock()
            deliverPresented(previous, handler: handler)
        }
        #else
        drawable.addPresentedHandler { [weak self] _ in
            guard let self else { return }
            self.captureLock.lock()
            self.capturedDrawableCount &+= 1
            self.captureLock.unlock()
            self.deliverPresented(drawable, handler: handler)
        }
        #endif

        return drawable
    }

    private func deliverPresented(_ drawable: CAMetalDrawable, handler: @escaping (CAMetalDrawable) -> Void) {
        if Thread.isMainThread {
            handler(drawable)
        } else {
            DispatchQueue.main.async { handler(drawable) }
        }
    }

    private func notifyRenderingSuspension(_ suspended: Bool, reason: String) {
        guard let callback = onRenderingSuspensionChanged else { return }
        if Thread.isMainThread {
            callback(suspended, reason)
        } else {
            DispatchQueue.main.async { callback(suspended, reason) }
        }
    }
}

/// `present` runs on the vo thread after `nextDrawable` returns. Commit and
/// flush that transaction too, or the thread's exit lays out the UIView
/// above this layer. MoltenVK also calls the timed present selectors.
private enum VoThreadPresent {
    static var installed = false
    static let lock = NSLock()

    static func install(on drawable: CAMetalDrawable) {
        lock.lock()
        defer { lock.unlock() }
        guard !installed else { return }
        guard let cls = object_getClass(drawable) else { return }
        let present = NSSelectorFromString("present")
        guard class_getInstanceMethod(cls, present) != nil else { return }
        installed = true
        wrapPlain(cls, present)
        wrapTimed(cls, NSSelectorFromString("presentAfterMinimumDuration:"))
        wrapTimed(cls, NSSelectorFromString("presentAtTime:"))
    }

    private static func wrapPlain(_ cls: AnyClass, _ selector: Selector) {
        guard let method = class_getInstanceMethod(cls, selector) else { return }
        let original = method_getImplementation(method)
        let call = unsafeBitCast(original, to: (@convention(c) (AnyObject, Selector) -> Void).self)
        let block: @convention(block) (AnyObject) -> Void = { object in
            present({ call(object, selector) }, layer: (object as? CAMetalDrawable)?.layer)
        }
        method_setImplementation(method, imp_implementationWithBlock(block))
    }

    private static func wrapTimed(_ cls: AnyClass, _ selector: Selector) {
        guard let method = class_getInstanceMethod(cls, selector) else { return }
        guard let encoding = method_getTypeEncoding(method) else { return }
        guard String(cString: encoding).contains("d") else { return }
        let original = method_getImplementation(method)
        let call = unsafeBitCast(
            original,
            to: (@convention(c) (AnyObject, Selector, CFTimeInterval) -> Void).self
        )
        let block: @convention(block) (AnyObject, CFTimeInterval) -> Void = { object, time in
            present({ call(object, selector, time) }, layer: (object as? CAMetalDrawable)?.layer)
        }
        method_setImplementation(method, imp_implementationWithBlock(block))
    }

    private static func present(_ call: () -> Void, layer: CALayer?) {
        // Still present after the layer is sealed. Dropping the drawable
        // leaves MoltenVK waiting on the presented handler, and the next
        // acquire never returns, so teardown cannot join `vo`. The
        // transaction runs only once the layer has left the UIView. A flush
        // while it is attached lays that view out on `vo`.
        if (layer as? MetalLayer)?.voMayCommitTransaction() == true {
            VoThreadTransactions.perform(call)
        } else {
            call()
        }
    }
}
