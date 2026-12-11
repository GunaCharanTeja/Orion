#pragma once

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "drawable.hpp"
#include "renderer_jni.hpp"
#include "cursor.hpp"

struct Window : public std::enable_shared_from_this<Window> {
    int id = 0;
    int width = 0;
    int height = 0;
    int x = 0;
    int y = 0;
    int z_order = 0;
    std::string className;
    bool mapped = false;
    bool inputOutput = false;
    bool compositeRedirected = false;
    bool hasContent = false;
    bool destroyed = false;
    std::unique_ptr<struct Drawable> drawable;
    Window *parent = nullptr;
    Cursor *cursor = nullptr;
    bool enabled = true;
    std::vector<Window *> children;
    std::mutex directLock;
    std::unordered_map<int, std::unique_ptr<struct Drawable>> directContents;
    std::atomic<Drawable *> externalContent{nullptr};
    Window *surface = nullptr;

    bool hasExternalContents() {
        return externalContent.load(std::memory_order_acquire) != nullptr;
    }
    
    bool isSurface() {
        return hasExternalContents() && width > 1 && height > 1;
    }
    
    bool hasSurface() {
        return surface != nullptr;
    }
    
    bool isHidden() {
        return hasSurface() && this->width == surface->width && this->height == surface->height;
    }
    
    int getRootX() {
        int rootX = x;
        auto window = parent;
        while (window != nullptr) {
            rootX += window->x;
            window = window->parent;
        }
        return rootX;
    }
    
    int getRootY() {
        int rootY = y;
        auto window = parent;
        while (window != nullptr) {
            rootY += window->y;
            window = window->parent;
        }
        return rootY;
    }
    
    bool isAncestorOf(Window *w) {
        auto window = this;
        
        while (window != nullptr) {
            if (window == w)
                return true;
            
            window = window->parent;    
        }
        
        return false;
    }
    
    bool isSibling(Window *w) {
        return this->parent == w->parent;
    }
    
    Window *getWindowSibling(Window *w) {
        auto window = this;
        
        while (window != nullptr) {
            if (window->isSibling(w))
                return window;
                
            window = window->parent;     
        }
        
        return window;
    }
    
    bool hasSiblings() {
        return this->parent != nullptr && this->parent->children.size() > 1;
    }
    
    bool isOnTop() {
        return this->parent == nullptr || this->parent->children.empty() || this->parent->children.back() == this;
    }
};

struct WindowLock {
    std::recursive_mutex mutex;

    std::unique_lock<std::recursive_mutex> lock() {
        return std::unique_lock<std::recursive_mutex>(mutex);
    }
};

class WindowManager {
    private:
        std::unordered_map<int, std::shared_ptr<struct Window>> windows;
        Window *rootWindow = nullptr;
        std::string unviewableWMClass;
    
    public:
        WindowLock windowLock;
        
        WindowManager() {}
        void changeZOrder(int stackMode, Window *window, Window *sibling);
        void disableAllDescendants(Window *window);
        std::shared_ptr<Window> getWindow(int id);
        void addWindow(int id, std::shared_ptr<struct Window> window);
        void deleteWindow(Window *window);
        void clear();
        Window* getRootWindow();
        void setRootWindow(Window *window); 
        void reparentWindow(Window *window, Window *parent);
        void setUnviewableWMClass(std::string className);
        std::string getUnviewableWMClass();
        std::unordered_map<int, std::shared_ptr<struct Window>>& getWindowTree();
};