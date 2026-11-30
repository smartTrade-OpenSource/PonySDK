/*
 * Copyright (c) 2026 PonySDK
 *  Owners:
 *  Luciano Broussal  <luciano.broussal AT gmail.com>
 *	Mathieu Barbier   <mathieu.barbier AT gmail.com>
 *	Nicolas Ciaravola <nicolas.ciaravola.pro AT gmail.com>
 *
 *  WebSite:
 *  http://code.google.com/p/pony-sdk/
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package com.ponysdk.core.ui.dropdown;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.After;
import org.junit.Test;

import com.ponysdk.core.ui.basic.Element;
import com.ponysdk.core.ui.basic.PWidget;
import com.ponysdk.core.ui.basic.PWindow;
import com.ponysdk.test.PEmulator;
import com.ponysdk.test.PSuite;

public class DropDownContainerTest extends PSuite {

    @After
    public void tearDown() {
        PWindow.getMain().getPRootPanel().clear();
    }

    @Test
    public void clickOnOpenedMultilevelRootDropDownClosesIt() {
        final DefaultDropDownContainerConfiguration configuration = new DefaultDropDownContainerConfiguration();
        configuration.enableMultilevel();
        final TestDropDown dropDown = attach(new TestDropDown(configuration));

        PEmulator.click(dropDown.mainButton);
        assertTrue(dropDown.isOpen());

        PEmulator.click(dropDown.mainButton);
        assertFalse(dropDown.isOpen());
    }

    @Test
    public void clickOnOpenedMultilevelSubLevelKeepsItOpen() {
        final DefaultDropDownContainerConfiguration parentConfiguration = new DefaultDropDownContainerConfiguration();
        parentConfiguration.enableMultilevel();
        final TestDropDown parent = attach(new TestDropDown(parentConfiguration));
        final DefaultDropDownContainerConfiguration subLevelConfiguration = new DefaultDropDownContainerConfiguration();
        subLevelConfiguration.enableMultilevel();
        final TestDropDown subLevel = attach(new TestDropDown(subLevelConfiguration));
        parent.defineAsMultiLevelParent(subLevel);

        PEmulator.click(subLevel.mainButton);
        assertTrue(subLevel.isOpen());

        PEmulator.click(subLevel.mainButton);
        assertTrue(subLevel.isOpen());
    }

    @Test
    public void clickOnOpenedSingleLevelSubLevelClosesIt() {
        final DefaultDropDownContainerConfiguration parentConfiguration = new DefaultDropDownContainerConfiguration();
        parentConfiguration.enableMultilevel();
        final TestDropDown parent = attach(new TestDropDown(parentConfiguration));
        final TestDropDown subLevel = attach(new TestDropDown(new DefaultDropDownContainerConfiguration()));
        parent.defineAsMultiLevelParent(subLevel);

        PEmulator.click(subLevel.mainButton);
        assertTrue(subLevel.isOpen());

        PEmulator.click(subLevel.mainButton);
        assertFalse(subLevel.isOpen());
    }

    @Test
    public void clickOnAMultilevelSubLevelWhoseContainerTheApplicationShowedLeavesItAsItIs() {
        final DefaultDropDownContainerConfiguration parentConfiguration = new DefaultDropDownContainerConfiguration();
        parentConfiguration.enableMultilevel();
        final TestDropDown parent = attach(new TestDropDown(parentConfiguration));
        final DefaultDropDownContainerConfiguration subLevelConfiguration = new DefaultDropDownContainerConfiguration();
        subLevelConfiguration.enableMultilevel();
        final TestDropDown subLevel = attach(new TestDropDown(subLevelConfiguration));
        parent.defineAsMultiLevelParent(subLevel);
        subLevel.getContainer().show();

        PEmulator.click(subLevel.mainButton);

        assertFalse(subLevel.isOpen());
        assertTrue(subLevel.getContainer().isVisible());
    }

    private static TestDropDown attach(final TestDropDown dropDown) {
        PWindow.getMain().add(dropDown.asWidget());
        return dropDown;
    }

    private static class TestDropDown extends DropDownContainer<String, DefaultDropDownContainerConfiguration> {

        private String value;

        TestDropDown(final DefaultDropDownContainerConfiguration configuration) {
            super(configuration);
        }

        @Override
        public String getValue() {
            return value;
        }

        @Override
        public void setValue(final String value) {
            this.value = value;
        }

        @Override
        protected PWidget createDefaultContainer() {
            return Element.newPFlowPanel();
        }

        @Override
        protected boolean isValueEmpty(final String value) {
            return value == null || value.isEmpty();
        }
    }
}
