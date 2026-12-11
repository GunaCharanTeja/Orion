#include "window.hpp"

void WindowManager::changeZOrder(int stackMode, Window *window, Window *sibling) {
    auto lock = windowLock.lock();
    auto parent = window->parent;
    if (!parent)
        return;
        
    parent->children.erase(std::remove(parent->children.begin(), parent->children.end(), window), parent->children.end());
    
    if (sibling) {
        auto it = std::find(parent->children.begin(), parent->children.end(), sibling);
        
        if (it != parent->children.end()) {
            if (stackMode == 1) {
                parent->children.insert(it + 1, window);
                window->z_order = sibling->z_order + 1;
            }
            else {
                parent->children.insert(it, window);
                window->z_order = sibling->z_order - 1;
            }
            return;
        }
    }
    
    if (stackMode == 1) {
        parent->children.push_back(window);
        int max = 0;
        for (auto& child : window->parent->children) {
            if (child->z_order > max)
                max = child->z_order;
        }
        window->z_order = max + 1;
    }    
    else {
        parent->children.insert(parent->children.begin(), window);
        int min = 0;
        for (auto& child : window->parent->children) {
            if (child->z_order < min)
                min = child->z_order;
        }
        window->z_order = min - 1;
    }    
}

void WindowManager::addWindow(int id, std::shared_ptr<struct Window> window) {
    auto lock = windowLock.lock();
    this->windows[id] = std::move(window);
}

std::shared_ptr<Window> WindowManager::getWindow(int id) {
    auto lock = windowLock.lock();
    
    auto it = windows.find(id);
    if (it == windows.end())
        return nullptr;
    
    return it->second;
}

void WindowManager::deleteWindow(Window *window) {
    if (!window)
        return;
    auto lock = windowLock.lock();
    for (auto childCopy = window->children; auto& child : childCopy)
        deleteWindow(child);
        
    auto parent = window->parent;
    
    if (parent) {
        parent->children.erase(std::remove(parent->children.begin(), 
            parent->children.end(), window), parent->children.end());
            
        if (window->isSurface() && parent->surface == window)
            parent->surface = nullptr;
    }

    if (rootWindow == window)
        rootWindow = nullptr;

    {
        std::lock_guard<std::mutex> dLock(window->directLock);
        window->destroyed = true;
        window->externalContent.store(nullptr, std::memory_order_release);
        window->directContents.clear();
    }
    this->windows.erase(window->id);
}

void WindowManager::clear() {
    auto lock = windowLock.lock();
    rootWindow = nullptr;
    for (auto &entry : windows) {
        std::lock_guard<std::mutex> dLock(entry.second->directLock);
        entry.second->destroyed = true;
        entry.second->externalContent.store(nullptr, std::memory_order_release);
        entry.second->directContents.clear();
    }
    this->windows.clear();
}

void WindowManager::reparentWindow(Window *window, Window *parent) {
    auto lock = windowLock.lock();
    auto oldParent = window->parent;
    
    if (oldParent != nullptr) {
        oldParent->children.erase(std::remove(oldParent->children.begin(),
            oldParent->children.end(), window), oldParent->children.end());
    }
    
    window->parent = parent;
    parent->children.push_back(window);
}

void WindowManager::setRootWindow(Window *window) {
    auto lock = windowLock.lock();
    this->rootWindow = window;
}

Window *WindowManager::getRootWindow() {
    return this->rootWindow;
}

std::unordered_map<int, std::shared_ptr<struct Window>>& WindowManager::getWindowTree() {
    return this->windows;
}

void WindowManager::setUnviewableWMClass(std::string className) {
    this->unviewableWMClass = className;
}

std::string WindowManager::getUnviewableWMClass() {
    return this->unviewableWMClass;
}