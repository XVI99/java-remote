#pragma once
#import <UIKit/UIKit.h>

static NSArray<NSNumber *> *JRHeights(void) { return @[@720, @1080, @1440]; }
static NSArray<NSNumber *> *JRFrameRates(void) { return @[@30, @60, @90, @120, @144]; }

static inline UISegmentedControl *JRSegments(NSString *label, NSArray<NSString *> *titles, NSInteger selected) {
    UISegmentedControl *control = [[UISegmentedControl alloc] initWithItems:titles];
    control.selectedSegmentIndex = selected >= 0 && selected < (NSInteger)titles.count ? selected : UISegmentedControlNoSegment;
    control.accessibilityLabel = label;
    NSLayoutConstraint *minimum = [control.heightAnchor constraintGreaterThanOrEqualToConstant:40];
    minimum.priority = 999; // Hidden stack pages must be able to collapse.
    minimum.active = YES;
    [control setContentCompressionResistancePriority:UILayoutPriorityDefaultLow forAxis:UILayoutConstraintAxisHorizontal];
    return control;
}

static inline void JRSelectSegment(UISegmentedControl *control, NSUInteger index) {
    NSInteger selected = index == NSNotFound ? UISegmentedControlNoSegment : (NSInteger)index;
    if (control.selectedSegmentIndex != selected) control.selectedSegmentIndex = selected;
}
